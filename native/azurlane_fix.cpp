// =============================================================================
// libazurlane_fix.so — Zero-dependency ELF GOT/PLT Hook + Pure Lua C API Patch
//
// Why pure Lua C API (instead of luaL_loadbuffer):
//   AzurLane's libtolua.so strips lj_parse (Lua source parser) and only keeps
//   lj_bcread (obfuscated LuaJIT 2.1 bytecode loader), rejecting plaintext Lua
//   with "cannot load incompatible bytecode". Calling Lua C API directly via
//   dlsym-resolved libtolua.so exports works identically across arm64-v8a,
//   x86_64, and x86 with zero bytecode-format fragility.
//
// Features implemented natively in Lua VM (coexists cleanly with JMBQ01/azurlan):
//   REQ-1: Sync JP dynamic login bg (loginbgJP_261119) via native pg.login timer
//          (extended to 2027-12-31 23:59:59) + B1 dependency preload fallback
//   REQ-2: Restore all 20 missing CN gallery_config entries (58 -> 78)
//   REQ-3: Restore _G.BG_RANDOM_RANGE = 12 (keep DIY MAX_COUNT = 12)
//   REQ-5: Hook LoadSpriteAsync / LoadSprite / PoolMgr.LoadAsset /
//          pg.AssetBundle.ChangeAssetName to auto-select ResCategories/FanHX/
//          inside loadingbg bundles whenever anti-harmony is active (not HXSet.isHx())
// =============================================================================

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <mutex>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#define LOG_TAG "AzurLaneFix"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#if defined(__LP64__)
using Elf_Ehdr = Elf64_Ehdr;
using Elf_Phdr = Elf64_Phdr;
using Elf_Dyn  = Elf64_Dyn;
using Elf_Sym  = Elf64_Sym;
using Elf_Rela = Elf64_Rela;
using Elf_Rel  = Elf64_Rel;
#define ELF_R_SYM(i) ELF64_R_SYM(i)
#else
using Elf_Ehdr = Elf32_Ehdr;
using Elf_Phdr = Elf32_Phdr;
using Elf_Dyn  = Elf32_Dyn;
using Elf_Sym  = Elf32_Sym;
using Elf_Rela = Elf32_Rela;
using Elf_Rel  = Elf32_Rel;
#define ELF_R_SYM(i) ELF32_R_SYM(i)
#endif

// Lua 5.1 / LuaJIT constants
static constexpr int LUA_GLOBALSINDEX = -10002;
static constexpr int LUA_MULTRET      = -1;
static constexpr int LUA_TNIL         = 0;
static constexpr int LUA_TNUMBER      = 3;
static constexpr int LUA_TSTRING      = 4;
static constexpr int LUA_TTABLE       = 5;
static constexpr int LUA_TFUNCTION    = 6;
static constexpr int LUA_TUSERDATA    = 7;

static inline int lua_upvalueindex(int i) { return LUA_GLOBALSINDEX - i; }

using lua_CFunction = int (*)(void *L);

// Lua C API function pointers (resolved dynamically from libtolua.so)
using fn_dlsym_t             = void *(*)(void *handle, const char *symbol);
using fn_luaL_loadbuffer_t   = int (*)(void *L, const char *buff, size_t sz, const char *name);
using fn_tolua_loadbuffer_t  = int (*)(void *L, const char *buff, int sz, const char *name);
using fn_lua_pcall_t         = int (*)(void *L, int nargs, int nresults, int errfunc);
using fn_lua_call_t          = void (*)(void *L, int nargs, int nresults);
using fn_lua_getfield_t      = void (*)(void *L, int idx, const char *k);
using fn_lua_setfield_t      = void (*)(void *L, int idx, const char *k);
using fn_lua_rawget_t        = void (*)(void *L, int idx);
using fn_lua_rawset_t        = void (*)(void *L, int idx);
using fn_lua_rawgeti_t       = void (*)(void *L, int idx, int n);
using fn_lua_rawseti_t       = void (*)(void *L, int idx, int n);
using fn_lua_createtable_t   = void (*)(void *L, int narr, int nrec);
using fn_lua_pushstring_t    = void (*)(void *L, const char *s);
using fn_lua_pushinteger_t   = void (*)(void *L, ptrdiff_t n);
using fn_lua_pushnumber_t    = void (*)(void *L, double n);
using fn_lua_pushboolean_t   = void (*)(void *L, int b);
using fn_lua_pushnil_t       = void (*)(void *L);
using fn_lua_pushvalue_t     = void (*)(void *L, int idx);
using fn_lua_pushcclosure_t  = void (*)(void *L, lua_CFunction fn, int n);
using fn_lua_type_t          = int (*)(void *L, int idx);
using fn_lua_tolstring_t     = const char *(*)(void *L, int idx, size_t *len);
using fn_lua_toboolean_t     = int (*)(void *L, int idx);
using fn_lua_tointeger_t     = ptrdiff_t (*)(void *L, int idx);
using fn_lua_objlen_t        = size_t (*)(void *L, int idx);
using fn_lua_gettop_t        = int (*)(void *L);
using fn_lua_settop_t        = void (*)(void *L, int idx);
using fn_lua_insert_t        = void (*)(void *L, int idx);
using fn_lua_remove_t        = void (*)(void *L, int idx);
using fn_lua_next_t          = int (*)(void *L, int idx);

static std::mutex g_mutex;
static JavaVM *g_jvm = nullptr;
static jobject g_asset_manager_global = nullptr;
static AAssetManager *g_asset_mgr = nullptr;
static std::string g_external_files_dir;
static std::atomic<bool> g_hook_installed{false};

static fn_dlsym_t             g_orig_dlsym            = nullptr;
static fn_luaL_loadbuffer_t   g_orig_luaL_loadbuffer  = nullptr;
static fn_tolua_loadbuffer_t  g_orig_tolua_loadbuffer = nullptr;
static fn_lua_pcall_t         g_orig_lua_pcall        = nullptr;
static fn_lua_call_t          g_lua_call              = nullptr;
static fn_lua_getfield_t      g_lua_getfield          = nullptr;
static fn_lua_setfield_t      g_lua_setfield          = nullptr;
static fn_lua_rawget_t        g_lua_rawget            = nullptr;
static fn_lua_rawset_t        g_lua_rawset            = nullptr;
static fn_lua_rawgeti_t       g_lua_rawgeti           = nullptr;
static fn_lua_rawseti_t       g_lua_rawseti           = nullptr;
static fn_lua_createtable_t   g_lua_createtable       = nullptr;
static fn_lua_pushstring_t    g_lua_pushstring        = nullptr;
static fn_lua_pushinteger_t   g_lua_pushinteger       = nullptr;
static fn_lua_pushnumber_t    g_lua_pushnumber        = nullptr;
static fn_lua_pushboolean_t   g_lua_pushboolean       = nullptr;
static fn_lua_pushnil_t       g_lua_pushnil           = nullptr;
static fn_lua_pushvalue_t     g_lua_pushvalue         = nullptr;
static fn_lua_pushcclosure_t  g_lua_pushcclosure      = nullptr;
static fn_lua_type_t          g_lua_type              = nullptr;
static fn_lua_tolstring_t     g_lua_tolstring         = nullptr;
static fn_lua_toboolean_t     g_lua_toboolean         = nullptr;
static fn_lua_tointeger_t     g_lua_tointeger         = nullptr;
static fn_lua_objlen_t        g_lua_objlen            = nullptr;
static fn_lua_gettop_t        g_lua_gettop            = nullptr;
static fn_lua_settop_t        g_lua_settop            = nullptr;
static fn_lua_insert_t        g_lua_insert            = nullptr;
static fn_lua_remove_t        g_lua_remove            = nullptr;
static fn_lua_next_t          g_lua_next              = nullptr;

static void *g_tolua_handle = nullptr;
static void *g_injected_L = nullptr;
static std::atomic<bool> g_in_inject{false};
static int g_probe_counter = 0;

static bool g_deps_preloaded = false;
static bool g_hooks_installed_lua = false;
static std::atomic<bool> g_manifest_redirected{false};
static std::unordered_map<std::string, std::string> g_fanhx_cache; // empty string = no FanHX

static inline void lua_pop(void *L, int n) { g_lua_settop(L, -(n) - 1); }

static std::string to_lower(const std::string &s) {
    std::string r = s;
    std::transform(r.begin(), r.end(), r.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    return r;
}

static bool has_global_raw(void *L, const char *name) {
    g_lua_pushstring(L, name);
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    int t = g_lua_type(L, -1);
    lua_pop(L, 1);
    return t != LUA_TNIL;
}

static void resolve_missing_lua_apis(void *handle) {
    if (!handle) return;
    fn_dlsym_t sym = g_orig_dlsym ? g_orig_dlsym : dlsym;
#define RESOLVE(var, name) if (!(var)) (var) = reinterpret_cast<decltype(var)>(sym(handle, #name))
    RESOLVE(g_orig_luaL_loadbuffer,  luaL_loadbuffer);
    RESOLVE(g_orig_tolua_loadbuffer, tolua_loadbuffer);
    RESOLVE(g_orig_lua_pcall,        lua_pcall);
    RESOLVE(g_lua_call,              lua_call);
    RESOLVE(g_lua_getfield,          lua_getfield);
    RESOLVE(g_lua_setfield,          lua_setfield);
    RESOLVE(g_lua_rawget,            lua_rawget);
    RESOLVE(g_lua_rawset,            lua_rawset);
    RESOLVE(g_lua_rawgeti,           lua_rawgeti);
    RESOLVE(g_lua_rawseti,           lua_rawseti);
    RESOLVE(g_lua_createtable,       lua_createtable);
    RESOLVE(g_lua_pushstring,        lua_pushstring);
    RESOLVE(g_lua_pushinteger,       lua_pushinteger);
    RESOLVE(g_lua_pushnumber,        lua_pushnumber);
    RESOLVE(g_lua_pushboolean,       lua_pushboolean);
    RESOLVE(g_lua_pushnil,           lua_pushnil);
    RESOLVE(g_lua_pushvalue,         lua_pushvalue);
    RESOLVE(g_lua_pushcclosure,      lua_pushcclosure);
    RESOLVE(g_lua_type,              lua_type);
    RESOLVE(g_lua_tolstring,         lua_tolstring);
    RESOLVE(g_lua_toboolean,         lua_toboolean);
    RESOLVE(g_lua_tointeger,         lua_tointeger);
    RESOLVE(g_lua_objlen,            lua_objlen);
    RESOLVE(g_lua_gettop,            lua_gettop);
    RESOLVE(g_lua_settop,            lua_settop);
    RESOLVE(g_lua_insert,            lua_insert);
    RESOLVE(g_lua_remove,            lua_remove);
    RESOLVE(g_lua_next,              lua_next);
#undef RESOLVE
}

static bool apis_ready() {
    return g_orig_lua_pcall && g_lua_call && g_lua_getfield && g_lua_setfield &&
           g_lua_rawget && g_lua_rawset && g_lua_rawgeti && g_lua_rawseti &&
           g_lua_createtable && g_lua_pushstring && g_lua_pushinteger &&
           g_lua_pushnumber && g_lua_pushboolean && g_lua_pushnil &&
           g_lua_pushvalue && g_lua_pushcclosure && g_lua_type &&
           g_lua_tolstring && g_lua_toboolean && g_lua_tointeger &&
           g_lua_objlen && g_lua_gettop && g_lua_settop &&
           g_lua_insert && g_lua_remove && g_lua_next;
}

// Push { "timer", { {y1,m1,d1}, {H1,M1,S1} }, { {y2,m2,d2}, {H2,M2,S2} } }
static void push_timer_table(void *L, int y1, int m1, int d1, int H1, int M1, int S1,
                             int y2, int m2, int d2, int H2, int M2, int S2) {
    auto push_triple = [&](int a, int b, int c) {
        g_lua_createtable(L, 3, 0);
        g_lua_pushinteger(L, a); g_lua_rawseti(L, -2, 1);
        g_lua_pushinteger(L, b); g_lua_rawseti(L, -2, 2);
        g_lua_pushinteger(L, c); g_lua_rawseti(L, -2, 3);
    };
    g_lua_createtable(L, 3, 0);
    g_lua_pushstring(L, "timer");
    g_lua_rawseti(L, -2, 1);

    g_lua_createtable(L, 2, 0);
    push_triple(y1, m1, d1); g_lua_rawseti(L, -2, 1);
    push_triple(H1, M1, S1); g_lua_rawseti(L, -2, 2);
    g_lua_rawseti(L, -2, 2);

    g_lua_createtable(L, 2, 0);
    push_triple(y2, m2, d2); g_lua_rawseti(L, -2, 1);
    push_triple(H2, M2, S2); g_lua_rawseti(L, -2, 2);
    g_lua_rawseti(L, -2, 3);
}

// =============================================================================
// B1 Fallback: Check if effect/loginbgjp_261119 is present in ResourceMgr manifest
// =============================================================================
static bool check_bundle_exists_in_manifest(void *L, const char *bundlePath) {
    int top = g_lua_gettop(L);
    bool exists = false;
    g_lua_getfield(L, LUA_GLOBALSINDEX, "ResourceMgr");
    if (g_lua_type(L, -1) == LUA_TTABLE || g_lua_type(L, -1) == LUA_TUSERDATA) {
        g_lua_getfield(L, -1, "Inst");
        if (g_lua_type(L, -1) != LUA_TNIL) {
            int instIdx = g_lua_gettop(L);
            g_lua_getfield(L, instIdx, "BundleExist");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushvalue(L, instIdx);
                g_lua_pushstring(L, bundlePath);
                if (g_orig_lua_pcall(L, 2, 1, 0) == 0) {
                    exists = (g_lua_toboolean(L, -1) != 0);
                }
            }
        }
    }
    g_lua_settop(L, top);
    return exists;
}

static void ensure_login_deps_loaded(void *L) {
    if (g_deps_preloaded) return;
    g_deps_preloaded = true;
    bool hasLoginBg = check_bundle_exists_in_manifest(L, "effect/loginbgjp_261119");
    LOGI("REQ-1 manifest check: BundleExist('effect/loginbgjp_261119') = %d", hasLoginBg ? 1 : 0);
}

// =============================================================================
// REQ-3: BG_RANDOM_RANGE = 12 (keep DIY MAX_COUNT = 12 untouched)
// =============================================================================
static void patch_random_range(void *L) {
    int top = g_lua_gettop(L);
    g_lua_getfield(L, LUA_GLOBALSINDEX, "BG_RANDOM_RANGE");
    ptrdiff_t oldVal = (g_lua_type(L, -1) == LUA_TNUMBER) ? g_lua_tointeger(L, -1) : -1;
    lua_pop(L, 1);

    g_lua_pushinteger(L, 12);
    g_lua_setfield(L, LUA_GLOBALSINDEX, "BG_RANDOM_RANGE");
    if (oldVal != 12) {
        LOGI("REQ-3: BG_RANDOM_RANGE updated %td -> 12", oldVal);
    }
    g_lua_settop(L, top);
}

// =============================================================================
// REQ-1: Sync JP dynamic login bg (loginbgJP_261119) via native pg.login timer
// =============================================================================
static void patch_login_config(void *L) {
    // Safety guard: never switch pg.login to loginbgJP_261119 unless our libunity.so
    // manifest hook actually redirected dependencies -> dependencies_patched AND the
    // bundle file exists, otherwise LoadingPanel:displayBG() crashes on nil criBgGo.
    if (!g_manifest_redirected.load() || !check_bundle_exists_in_manifest(L, "effect/loginbgjp_261119")) {
        static bool warnedOnce = false;
        if (!warnedOnce) {
            warnedOnce = true;
            LOGW("REQ-1: manifest_redirected=%d or bundle missing; skipping pg.login override to prevent loading freeze",
                 g_manifest_redirected.load() ? 1 : 0);
        }
        return;
    }

    int top = g_lua_gettop(L);
    g_lua_getfield(L, LUA_GLOBALSINDEX, "pg");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int pgIdx = g_lua_gettop(L);

    g_lua_getfield(L, pgIdx, "login");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int loginCfgIdx = g_lua_gettop(L);

    g_lua_getfield(L, pgIdx, "base");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    g_lua_getfield(L, -1, "login");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int baseLoginIdx = g_lua_gettop(L);

    static constexpr int JP_DYN_ID = 10599;

    // Build pg.base.login[10599]
    g_lua_pushinteger(L, JP_DYN_ID);
    g_lua_createtable(L, 0, 8);
    g_lua_pushinteger(L, 1);               g_lua_setfield(L, -2, "op_play");
    g_lua_pushinteger(L, 0);               g_lua_setfield(L, -2, "effective_channel");
    g_lua_pushinteger(L, JP_DYN_ID);       g_lua_setfield(L, -2, "id");
    g_lua_pushstring(L, "login");          g_lua_setfield(L, -2, "login_static");
    g_lua_pushstring(L, "loginbgJP_261119"); g_lua_setfield(L, -2, "login_cri");
    g_lua_pushstring(L, "");               g_lua_setfield(L, -2, "bgm");
    push_timer_table(L, 2026, 11, 19, 0, 0, 0, 2026, 12, 15, 23, 59, 59);
    g_lua_setfield(L, -2, "date");
    push_timer_table(L, 2026, 11, 19, 0, 0, 0, 2026, 12, 15, 23, 59, 59);
    g_lua_setfield(L, -2, "op_time");
    g_lua_rawset(L, baseLoginIdx);

    // Clear cache rawset(pg.login, JP_DYN_ID, nil)
    g_lua_pushinteger(L, JP_DYN_ID);
    g_lua_pushnil(L);
    g_lua_rawset(L, loginCfgIdx);

    // Defer any overlapping active CN timer entries (id != 1 && id != JP_DYN_ID)
    g_lua_getfield(L, loginCfgIdx, "all");
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        int allIdx = g_lua_gettop(L);
        size_t len = g_lua_objlen(L, allIdx);
        bool exists = false;

        // Obtain pg.TimeMgr.GetInstance()
        int tmIdx = 0;
        g_lua_getfield(L, pgIdx, "TimeMgr");
        if (g_lua_type(L, -1) == LUA_TTABLE) {
            g_lua_getfield(L, -1, "GetInstance");
            if (g_lua_type(L, -1) == LUA_TFUNCTION && g_orig_lua_pcall(L, 0, 1, 0) == 0) {
                if (g_lua_type(L, -1) == LUA_TTABLE || g_lua_type(L, -1) == LUA_TUSERDATA) {
                    tmIdx = g_lua_gettop(L);
                }
            }
        }

        // Check if our JP_DYN_ID timer is currently active before deferring overlapping CN timers
        bool jpDynActive = false;
        if (tmIdx != 0) {
            g_lua_rawgeti(L, baseLoginIdx, JP_DYN_ID);
            if (g_lua_type(L, -1) == LUA_TTABLE) {
                g_lua_getfield(L, -1, "date");
                if (g_lua_type(L, -1) == LUA_TTABLE) {
                    int jpDateIdx = g_lua_gettop(L);
                    g_lua_getfield(L, tmIdx, "inTime");
                    if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                        g_lua_pushvalue(L, tmIdx);
                        g_lua_pushvalue(L, jpDateIdx);
                        if (g_orig_lua_pcall(L, 2, 1, 0) == 0) {
                            jpDynActive = (g_lua_toboolean(L, -1) != 0);
                            lua_pop(L, 1);
                        } else {
                            lua_pop(L, 1);
                        }
                    } else {
                        lua_pop(L, 1);
                    }
                }
                lua_pop(L, 1); // date
            }
            lua_pop(L, 1); // jp entry
        }

        for (size_t i = 1; i <= len; ++i) {
            g_lua_rawgeti(L, allIdx, static_cast<int>(i));
            ptrdiff_t id = (g_lua_type(L, -1) == LUA_TNUMBER) ? g_lua_tointeger(L, -1) : 0;
            lua_pop(L, 1);

            if (id == JP_DYN_ID) {
                exists = true;
                continue;
            }
            if (id <= 1 || tmIdx == 0 || !jpDynActive) continue;

            // Check pg.base.login[id].date
            g_lua_rawgeti(L, baseLoginIdx, static_cast<int>(id));
            if (g_lua_type(L, -1) == LUA_TTABLE) {
                int entryIdx = g_lua_gettop(L);
                g_lua_getfield(L, entryIdx, "date");
                if (g_lua_type(L, -1) == LUA_TTABLE) {
                    int dateIdx = g_lua_gettop(L);
                    g_lua_rawgeti(L, dateIdx, 1);
                    const char *tag = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : nullptr;
                    bool isTimer = (tag && strcmp(tag, "timer") == 0);
                    lua_pop(L, 1);
                    if (isTimer) {
                        g_lua_getfield(L, tmIdx, "inTime");
                        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                            g_lua_pushvalue(L, tmIdx);
                            g_lua_pushvalue(L, dateIdx);
                            if (g_orig_lua_pcall(L, 2, 1, 0) == 0) {
                                bool active = g_lua_toboolean(L, -1) != 0;
                                lua_pop(L, 1);
                                if (active) {
                                    push_timer_table(L, 2028, 1, 1, 0, 0, 0, 2028, 1, 2, 0, 0, 0);
                                    g_lua_setfield(L, entryIdx, "date");
                                    g_lua_pushinteger(L, id);
                                    g_lua_pushnil(L);
                                    g_lua_rawset(L, loginCfgIdx);
                                    LOGI("REQ-1: Deferred overlapping CN login id=%td", id);
                                }
                            } else {
                                lua_pop(L, 1);
                            }
                        } else {
                            lua_pop(L, 1);
                        }
                    }
                }
                lua_pop(L, 1); // date
            }
            lua_pop(L, 1); // entry
        }

        if (!exists) {
            g_lua_pushinteger(L, JP_DYN_ID);
            g_lua_rawseti(L, allIdx, static_cast<int>(len + 1));
        }
    }

    // Log current getLoginConfig() result once
    static bool loggedOnce = false;
    if (!loggedOnce) {
        loggedOnce = true;
        g_lua_settop(L, top);
        g_lua_getfield(L, LUA_GLOBALSINDEX, "getLoginConfig");
        if (g_lua_type(L, -1) == LUA_TFUNCTION && g_orig_lua_pcall(L, 0, 3, 0) == 0) {
            int isCri = g_lua_toboolean(L, -3);
            const char *bgPath = g_lua_tolstring(L, -2, nullptr);
            const char *bgm = g_lua_tolstring(L, -1, nullptr);
            LOGI("REQ-1: pg.login patched! getLoginConfig() => isCri=%d bgPath=%s bgm=%s",
                 isCri, bgPath ? bgPath : "(nil)", bgm ? bgm : "(nil)");
        }
    }

    g_lua_settop(L, top);
}

// =============================================================================
// REQ-2: Restore all 20 missing CN gallery_config entries (58 -> 78)
// =============================================================================
struct GalleryEntry {
    int id;
    const char *illustration;
};

static constexpr GalleryEntry kMissingGalleryEntries[] = {
    {1,    "gallerypic1"},
    {5,    "gallerypic5"},
    {8,    "gallerypic8"},
    {10,   "gallerypic10"},
    {13,   "gallerypic13"},
    {14,   "gallerypic14"},
    {15,   "gallerypic15"},
    {17,   "gallerypic17"},
    {18,   "gallerypic18"},
    {19,   "gallerypic19"},
    {20,   "gallerypic20"},
    {22,   "gallerypic22"},
    {25,   "gallerypic25"},
    {26,   "gallerypic26"},
    {27,   "gallerypic27"},
    {37,   "gallerypic37"},
    {38,   "gallerypic38"},
    {39,   "gallerypic39"},
    {1003, "bg_3"},
    {1011, "bg_11"},
};

static void patch_gallery_config(void *L) {
    int top = g_lua_gettop(L);
    g_lua_getfield(L, LUA_GLOBALSINDEX, "pg");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int pgIdx = g_lua_gettop(L);

    g_lua_getfield(L, pgIdx, "gallery_config");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int gcIdx = g_lua_gettop(L);

    g_lua_getfield(L, pgIdx, "base");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    g_lua_getfield(L, -1, "gallery_config");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int baseGcIdx = g_lua_gettop(L);

    g_lua_getfield(L, gcIdx, "all");
    if (g_lua_type(L, -1) != LUA_TTABLE) { g_lua_settop(L, top); return; }
    int allIdx = g_lua_gettop(L);

    std::unordered_set<int> existing;
    std::vector<int> allIds;
    size_t len = g_lua_objlen(L, allIdx);
    allIds.reserve(len + 24);
    for (size_t i = 1; i <= len; ++i) {
        g_lua_rawgeti(L, allIdx, static_cast<int>(i));
        if (g_lua_type(L, -1) == LUA_TNUMBER) {
            int id = static_cast<int>(g_lua_tointeger(L, -1));
            existing.insert(id);
            allIds.push_back(id);
        }
        lua_pop(L, 1);
    }

    int added = 0;
    for (const auto &e : kMissingGalleryEntries) {
        g_lua_rawgeti(L, baseGcIdx, e.id);
        bool hasBase = (g_lua_type(L, -1) != LUA_TNIL);
        lua_pop(L, 1);

        if (!hasBase) {
            g_lua_pushinteger(L, e.id);
            g_lua_createtable(L, 0, 10);
            int newTblIdx = g_lua_gettop(L);

            // Clone all default fields from an existing CN template entry (id=2 for <1000, id=1001 for >=1000)
            // so any new 9.8.x fields (e.g. DIY loading flags) are automatically inherited.
            int tplId = (e.id >= 1000) ? 1001 : 2;
            g_lua_rawgeti(L, baseGcIdx, tplId);
            if (g_lua_type(L, -1) == LUA_TTABLE) {
                int tplIdx = g_lua_gettop(L);
                g_lua_pushnil(L);
                while (g_lua_next(L, tplIdx) != 0) {
                    // key at -2, value at -1
                    g_lua_pushvalue(L, -2); // dup key
                    g_lua_pushvalue(L, -2); // dup value
                    g_lua_rawset(L, newTblIdx);
                    lua_pop(L, 1); // pop value, keep key
                }
            }
            lua_pop(L, 1); // pop tpl

            // Override entry-specific fields
            g_lua_pushinteger(L, 0);               g_lua_setfield(L, newTblIdx, "unlock_other");
            g_lua_pushstring(L, "");               g_lua_setfield(L, newTblIdx, "name");
            g_lua_pushinteger(L, 1);               g_lua_setfield(L, newTblIdx, "year");
            g_lua_pushinteger(L, e.id);            g_lua_setfield(L, newTblIdx, "id");
            g_lua_pushstring(L, "");               g_lua_setfield(L, newTblIdx, "illustrate");
            g_lua_pushstring(L, e.illustration);   g_lua_setfield(L, newTblIdx, "illustration");

            g_lua_createtable(L, 2, 0);
            g_lua_pushinteger(L, 1); g_lua_rawseti(L, -2, 1);
            g_lua_pushinteger(L, 0); g_lua_rawseti(L, -2, 2);
            g_lua_setfield(L, newTblIdx, "unlock_level");

            g_lua_createtable(L, 0, 0);
            g_lua_setfield(L, newTblIdx, "unlock_cost");

            g_lua_rawset(L, baseGcIdx);

            // Clear cache rawset(pg.gallery_config, id, nil)
            g_lua_pushinteger(L, e.id);
            g_lua_pushnil(L);
            g_lua_rawset(L, gcIdx);
        }

        if (existing.find(e.id) == existing.end()) {
            existing.insert(e.id);
            allIds.push_back(e.id);
            ++added;
        }
    }

    // Always sort allIds in C++ and write back via lua_rawseti to bypass confNEO's
    // read-only __newindex metatable (which caused table.sort(pg.gallery_config.all) to fail silently).
    bool needsSort = (added > 0);
    if (!needsSort) {
        for (size_t i = 1; i < allIds.size(); ++i) {
            if (allIds[i] < allIds[i - 1]) {
                needsSort = true;
                break;
            }
        }
    }
    if (needsSort) {
        std::sort(allIds.begin(), allIds.end());
        for (size_t i = 0; i < allIds.size(); ++i) {
            g_lua_pushinteger(L, allIds[i]);
            g_lua_rawseti(L, allIdx, static_cast<int>(i + 1));
        }
        LOGI("REQ-2: gallery_config patched & rawseti-sorted! added=%d total=%zu (first=%d last=%d)",
             added, allIds.size(), allIds.empty() ? 0 : allIds.front(), allIds.empty() ? 0 : allIds.back());
    }

    g_lua_settop(L, top);
}

// =============================================================================
// REQ-5: Redirect loadingbg bundles containing ResCategories/FanHX/ to FanHX
//        when anti-harmony is active (not HXSet.isHx())
// =============================================================================
static bool is_anti_harmony_active(void *L) {
    int top = g_lua_gettop(L);
    bool active = false;
    g_lua_getfield(L, LUA_GLOBALSINDEX, "HXSet");
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        g_lua_getfield(L, -1, "isHx");
        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
            if (g_orig_lua_pcall(L, 0, 1, 0) == 0) {
                active = (g_lua_toboolean(L, -1) == 0);
            }
        }
    }
    g_lua_settop(L, top);
    return active;
}

// Static FanHX map built from all 51 loadingbg/* AssetBundles in CN 9.8.3 + live 9.8.160.
// Avoids calling ResourceMgr.Inst:loadAssetBundleSync (removed from 9.8.3 Lua bindings).
static const std::unordered_map<std::string, std::string> &get_static_fanhx_map() {
    static const std::unordered_map<std::string, std::string> kMap = {
        {"loadingbg/bg_1",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_1.jpg"},
        {"loadingbg/bg_2",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_2.jpg"},
        {"loadingbg/bg_3",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_3.jpg"},
        {"loadingbg/bg_4",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_4.jpg"},
        {"loadingbg/bg_5",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_5.jpg"},
        {"loadingbg/bg_6",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_6.jpg"},
        {"loadingbg/bg_7",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_7.jpg"},
        {"loadingbg/bg_8",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_8.jpg"},
        {"loadingbg/bg_9",           "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_9.jpg"},
        {"loadingbg/bg_10",          "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_10.jpg"},
        {"loadingbg/bg_11",          "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_11.jpg"},
        {"loadingbg/bg_12",          "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/bg_12.jpg"},
        {"loadingbg/login",          "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login.jpg"},
        {"loadingbg/login_0214",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_0214.jpg"},
        {"loadingbg/login_0227",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_0227.jpg"},
        {"loadingbg/login_0614",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_0614.jpg"},
        {"loadingbg/login_0813",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_0813.jpg"},
        {"loadingbg/login_0820",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_0820.jpg"},
        {"loadingbg/login_1031",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_1031.jpg"},
        {"loadingbg/login_260924",   "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_260924.jpg"},
        {"loadingbg/login_ryza",     "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/login_ryza.jpg"},
    };
    return kMap;
}

static std::string resolve_fanhx_for_path(void *L, const char *abPath, const char *assetName) {
    if (!abPath) return "";
    std::string lowPath = to_lower(abPath);
    while (!lowPath.empty() && lowPath.front() == '/') lowPath.erase(lowPath.begin());
    if (lowPath.size() > 3 && lowPath.compare(lowPath.size() - 3, 3, ".ys") == 0) {
        lowPath.erase(lowPath.size() - 3);
    }
    if (lowPath.find("loadingbg/") == std::string::npos) return "";
    if (!is_anti_harmony_active(L)) return "";
    if (assetName && to_lower(assetName).find("/rescategories/") != std::string::npos) return "";

    auto it = g_fanhx_cache.find(lowPath);
    if (it != g_fanhx_cache.end()) {
        return it->second;
    }

    std::string found;
    const auto &staticMap = get_static_fanhx_map();
    auto sit = staticMap.find(lowPath);
    if (sit != staticMap.end()) {
        found = sit->second;
    }

    g_fanhx_cache[lowPath] = found;
    if (!found.empty()) {
        LOGI("REQ-5: FanHX matched: %s -> %s", lowPath.c_str(), found.c_str());
    }
    return found;
}

static std::string normalize_loadingbg_path(const char *abPath) {
    if (!abPath) return "";
    std::string lowPath = to_lower(abPath);
    while (!lowPath.empty() && lowPath.front() == '/') lowPath.erase(lowPath.begin());
    if (lowPath.size() > 3 && lowPath.compare(lowPath.size() - 3, 3, ".ys") == 0) {
        lowPath.erase(lowPath.size() - 3);
    }
    size_t hxPos = lowPath.find("loadingbg_hx/");
    if (hxPos != std::string::npos) {
        lowPath.replace(hxPos, 13, "loadingbg/");
    }
    if (lowPath.find("loadingbg/") == std::string::npos) return "";
    return lowPath;
}

static std::string make_dynamic_fanhx_candidate(const std::string &lowPath) {
    static constexpr const char kPrefix[] = "loadingbg/";
    size_t pos = lowPath.find(kPrefix);
    if (pos == std::string::npos) return "";
    std::string key = lowPath.substr(pos + sizeof(kPrefix) - 1);
    if (key.empty()) return "";
    if (key.size() >= 3 && key.compare(key.size() - 3, 3, "_hx") == 0) return "";
    return "Assets/ResCategories/FanHX/ArtResource/Atlas/LoadingBG/" + key + ".jpg";
}

static bool is_unity_obj_valid(void *L, int idx) {
    if (g_lua_type(L, idx) == LUA_TNIL) return false;
    int top = g_lua_gettop(L);
    bool valid = true;
    g_lua_pushstring(L, "IsNil");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TFUNCTION) {
        g_lua_pushvalue(L, idx);
        if (g_orig_lua_pcall(L, 1, 1, 0) == 0) {
            if (g_lua_toboolean(L, -1) != 0) valid = false;
        }
    }
    g_lua_settop(L, top);
    return valid;
}

// Probe callback for dynamically discovering FanHX assets inside newly added loadingbg/* bundles
// Upvalues: 1=orig_LoadSpriteAsync, 2=orig_path, 3=orig_name_or_nil, 4=orig_cb, 5=lowPath, 6=candidate_fh
static int c_fanhx_probe_cb(void *L) {
    int nargs = g_lua_gettop(L);
    const char *lowPath = g_lua_tolstring(L, lua_upvalueindex(5), nullptr);
    const char *candFh  = g_lua_tolstring(L, lua_upvalueindex(6), nullptr);

    if (nargs >= 1 && is_unity_obj_valid(L, 1)) {
        if (lowPath && candFh) {
            g_fanhx_cache[lowPath] = candFh;
            LOGI("REQ-5: Dynamic FanHX verified: %s -> %s", lowPath, candFh);
        }
        g_lua_pushvalue(L, lua_upvalueindex(4)); // orig_cb
        g_lua_pushvalue(L, 1);                   // sprite
        g_lua_call(L, 1, LUA_MULTRET);
        return g_lua_gettop(L) - nargs;
    }

    if (lowPath) {
        g_fanhx_cache[lowPath] = "";
        LOGI("REQ-5: No FanHX in %s; falling back to default sprite", lowPath);
    }
    g_lua_pushvalue(L, lua_upvalueindex(1)); // orig_LoadSpriteAsync
    g_lua_pushvalue(L, lua_upvalueindex(2)); // orig_path
    if (g_lua_type(L, lua_upvalueindex(3)) == LUA_TSTRING) {
        g_lua_pushvalue(L, lua_upvalueindex(3)); // orig_name
        g_lua_pushvalue(L, lua_upvalueindex(4)); // orig_cb
        g_lua_call(L, 3, LUA_MULTRET);
    } else {
        g_lua_pushvalue(L, lua_upvalueindex(4)); // orig_cb
        g_lua_call(L, 2, LUA_MULTRET);
    }
    return g_lua_gettop(L) - nargs;
}

// Hook 1: _G.LoadSpriteAsync(path, [name], cb, ...)
static int c_hook_LoadSpriteAsync(void *L) {
    int nargs = g_lua_gettop(L);
    if (nargs >= 2 && g_lua_type(L, 1) == LUA_TSTRING) {
        const char *path = g_lua_tolstring(L, 1, nullptr);
        std::string lowPath = normalize_loadingbg_path(path);
        if (!lowPath.empty()) {
            int t2 = g_lua_type(L, 2);
            int t3 = (nargs >= 3) ? g_lua_type(L, 3) : -1;
            const char *arg2Str = (t2 == LUA_TSTRING) ? g_lua_tolstring(L, 2, nullptr) : nullptr;
            bool antiHx = is_anti_harmony_active(L);

            int cbIdx = 0;
            bool hasNameArg = false;
            if (t2 == LUA_TFUNCTION) {
                cbIdx = 2;
            } else if (nargs >= 3 && t2 == LUA_TSTRING && t3 == LUA_TFUNCTION) {
                // Skip if caller already passed a FanHX path
                std::string lowName = arg2Str ? to_lower(arg2Str) : "";
                if (lowName.find("fanhx") == std::string::npos) {
                    cbIdx = 3;
                    hasNameArg = true;
                }
            }

            if (cbIdx > 0 && antiHx) {
                auto call_with_fanhx = [&](const char *fhStr, int useCbIdx) -> bool {
                    // Use orig_LoadSpriteAsync(lowPath, fhStr, cb) directly
                    g_lua_pushvalue(L, lua_upvalueindex(1));
                    g_lua_pushstring(L, lowPath.c_str());
                    g_lua_pushstring(L, fhStr);
                    g_lua_pushvalue(L, useCbIdx);
                    if (g_orig_lua_pcall(L, 3, 1, 0) == 0) {
                        return true;
                    }
                    const char *err = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : "(non-string)";
                    LOGW("REQ-5: LoadSpriteAsync(%s, %s) pcall error: %s", lowPath.c_str(), fhStr, err ? err : "(null)");
                    return false;
                };

                // 1. Check cache & static map first
                auto cit = g_fanhx_cache.find(lowPath);
                if (cit != g_fanhx_cache.end()) {
                    if (!cit->second.empty()) {
                        if (call_with_fanhx(cit->second.c_str(), cbIdx)) return 1;
                        g_lua_settop(L, nargs);
                    }
                } else {
                    const auto &staticMap = get_static_fanhx_map();
                    auto sit = staticMap.find(lowPath);
                    if (sit != staticMap.end()) {
                        g_fanhx_cache[lowPath] = sit->second;
                        LOGI("REQ-5: FanHX matched: %s -> %s", lowPath.c_str(), sit->second.c_str());
                        if (call_with_fanhx(sit->second.c_str(), cbIdx)) return 1;
                        g_lua_settop(L, nargs);
                    } else {
                        // 2. Dynamic probe for newly added event loadingbg/* (e.g. loadingbg/login_261216)
                        std::string candFh = make_dynamic_fanhx_candidate(lowPath);
                        if (!candFh.empty()) {
                            LOGI("REQ-5: Probing dynamic FanHX for %s -> %s", lowPath.c_str(), candFh.c_str());
                            g_lua_pushvalue(L, lua_upvalueindex(1)); // 1: orig_LoadSpriteAsync
                            g_lua_pushvalue(L, 1);                   // 2: orig_path
                            if (hasNameArg) g_lua_pushvalue(L, 2);
                            else g_lua_pushnil(L);                   // 3: orig_name_or_nil
                            g_lua_pushvalue(L, cbIdx);               // 4: orig_cb
                            g_lua_pushstring(L, lowPath.c_str());    // 5: lowPath
                            g_lua_pushstring(L, candFh.c_str());     // 6: candFh
                            g_lua_pushcclosure(L, &c_fanhx_probe_cb, 6);
                            int probeCbIdx = g_lua_gettop(L);
                            if (call_with_fanhx(candFh.c_str(), probeCbIdx)) return 1;
                            g_lua_settop(L, nargs);
                        }
                    }
                }
            }
        }
    }
    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

// Hook 2: _G.LoadSprite(path, [name], ...)
static int c_hook_LoadSprite(void *L) {
    int nargs = g_lua_gettop(L);
    if (nargs >= 1 && g_lua_type(L, 1) == LUA_TSTRING) {
        const char *path = g_lua_tolstring(L, 1, nullptr);
        const char *name = (nargs >= 2 && g_lua_type(L, 2) == LUA_TSTRING) ? g_lua_tolstring(L, 2, nullptr) : "";
        std::string fh = resolve_fanhx_for_path(L, path, name);
        if (!fh.empty()) {
            if (nargs >= 2) {
                g_lua_pushstring(L, fh.c_str());
                g_lua_insert(L, 2);
                g_lua_remove(L, 3);
            } else {
                g_lua_pushstring(L, fh.c_str());
                nargs = 2;
            }
        }
    }
    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

// Hook 3: PoolMgr.LoadAsset(self, path, name, typ, async, cb, clearRef, unload)
static int c_hook_PoolMgr_LoadAsset(void *L) {
    int nargs = g_lua_gettop(L);
    if (nargs >= 3 && g_lua_type(L, 2) == LUA_TSTRING) {
        const char *path = g_lua_tolstring(L, 2, nullptr);
        const char *name = (g_lua_type(L, 3) == LUA_TSTRING) ? g_lua_tolstring(L, 3, nullptr) : "";
        std::string fh = resolve_fanhx_for_path(L, path, name);
        if (!fh.empty()) {
            g_lua_pushstring(L, fh.c_str());
            g_lua_insert(L, 3);
            g_lua_remove(L, 4);
        }
    }
    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

// =============================================================================
// REQ-6: Hide bottom non-functional login overlay (black bar, 4-line notice,
//        CADPA age badge, filing icon, CRIWARE logo) without touching login UI
// =============================================================================
static void hide_login_bottom_nodes(void *L, int selfIdx) {
    int top = g_lua_gettop(L);
    g_lua_getfield(L, selfIdx, "_tf");
    if (g_lua_type(L, -1) == LUA_TNIL) {
        g_lua_settop(L, top);
        return;
    }
    int tfIdx = g_lua_gettop(L);

    g_lua_getfield(L, LUA_GLOBALSINDEX, "setActive");
    if (g_lua_type(L, -1) != LUA_TFUNCTION) {
        g_lua_settop(L, top);
        return;
    }
    int setActiveIdx = g_lua_gettop(L);

    // Keep adapt/criware visible so ALAS LOGIN_CHECK template matching works on restart
    static constexpr const char *kHidePaths[] = {
        "background/info",
        "adapt/age",
        "adapt/filingBtn",
    };

    int hiddenCount = 0;
    for (const char *path : kHidePaths) {
        g_lua_getfield(L, tfIdx, "Find");
        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
            g_lua_pushvalue(L, tfIdx);
            g_lua_pushstring(L, path);
            if (g_orig_lua_pcall(L, 2, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
                int nodeIdx = g_lua_gettop(L);
                g_lua_pushvalue(L, setActiveIdx);
                g_lua_pushvalue(L, nodeIdx);
                g_lua_pushboolean(L, 0);
                if (g_orig_lua_pcall(L, 2, 0, 0) == 0) {
                    ++hiddenCount;
                }
            }
        }
        g_lua_settop(L, setActiveIdx);
    }

    LOGI("LoginUI cleanup: hidden %d/%zu bottom overlay nodes (info/age/filingBtn; criware kept for ALAS)",
         hiddenCount, sizeof(kHidePaths) / sizeof(kHidePaths[0]));

    // Subtle semi-transparency for functional dark-background buttons so they barely obstruct login art
    g_lua_settop(L, tfIdx);
    g_lua_getfield(L, LUA_GLOBALSINDEX, "setImageAlpha");
    if (g_lua_type(L, -1) == LUA_TFUNCTION) {
        int setAlphaIdx = g_lua_gettop(L);
        struct AlphaTarget {
            const char *path;
            double alpha;
        };
        static constexpr AlphaTarget kAlphaTargets[] = {
            {"adapt/current_server",       0.35}, // dark bar only; child server_name/Text stay crisp
            {"adapt/bg_lay/buttons/opBtn", 0.42},
            {"adapt/btns/private_btn",     0.42},
            {"adapt/btns/Licence_btn",     0.42},
            {"adapt/btns/repair_button",   0.42},
        };
        int tunedCount = 0;
        for (const auto &t : kAlphaTargets) {
            g_lua_getfield(L, tfIdx, "Find");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushvalue(L, tfIdx);
                g_lua_pushstring(L, t.path);
                if (g_orig_lua_pcall(L, 2, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
                    int nodeIdx = g_lua_gettop(L);
                    g_lua_pushvalue(L, setAlphaIdx);
                    g_lua_pushvalue(L, nodeIdx);
                    g_lua_pushnumber(L, t.alpha);
                    if (g_orig_lua_pcall(L, 2, 0, 0) == 0) {
                        ++tunedCount;
                    }
                }
            }
            g_lua_settop(L, setAlphaIdx);
        }
        LOGI("LoginUI cleanup: tuned alpha on %d/%zu functional button nodes",
             tunedCount, sizeof(kAlphaTargets) / sizeof(kAlphaTargets[0]));
    }
    g_lua_settop(L, top);
}

static bool run_protected(void *L, lua_CFunction fn, const char *tag);
static int c_apply_lua_hooks(void *L);

static int c_hook_LoginScene_didEnter(void *L) {
    int nargs = g_lua_gettop(L);
    // By LoginScene.didEnter, include.lua (incl. Mgr/Include -> PoolMgr) has fully finished
    run_protected(L, &c_apply_lua_hooks, "REQ-5/7");
    // Keep a copy of self (arg 1) before invoking original didEnter
    bool hasSelf = (nargs >= 1 && g_lua_type(L, 1) == LUA_TTABLE);
    int selfCopyIdx = 0;
    if (hasSelf) {
        g_lua_pushvalue(L, 1);
        selfCopyIdx = g_lua_gettop(L);
    }

    // Call original LoginScene.didEnter(...)
    g_lua_pushvalue(L, lua_upvalueindex(1));
    for (int i = 1; i <= nargs; ++i) {
        g_lua_pushvalue(L, i);
    }
    int callRet = g_orig_lua_pcall(L, nargs, 0, 0);
    if (callRet != 0) {
        const char *err = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : "(non-string)";
        LOGW("LoginScene.didEnter original error (%d): %s", callRet, err ? err : "(null)");
        lua_pop(L, 1);
    }

    if (hasSelf) {
        hide_login_bottom_nodes(L, selfCopyIdx);
    }
    return 0;
}

// Hook 4: _G.getLoginConfig(...) — lazy re-assertion of REQ-1/2/3/5 + LoginScene hook
static void install_lua_hooks(void *L);

// Protected runner: invokes a lua_CFunction inside lua_pcall so any LuaJIT error
// (including __index metamethod errors) is caught safely and logged instead of crashing.
static bool run_protected(void *L, lua_CFunction fn, const char *tag) {
    int top = g_lua_gettop(L);
    g_lua_pushcclosure(L, fn, 0);
    int ret = g_orig_lua_pcall(L, 0, 0, 0);
    if (ret != 0) {
        const char *err = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : "(non-string error)";
        LOGW("Protected %s caught Lua error (%d): %s", tag, ret, err ? err : "(null)");
        g_lua_settop(L, top);
        return false;
    }
    g_lua_settop(L, top);
    return true;
}

static int c_apply_random_range(void *L) { patch_random_range(L); return 0; }
static int c_apply_login_deps(void *L)   { ensure_login_deps_loaded(L); return 0; }
static int c_apply_login_config(void *L) { patch_login_config(L); return 0; }
static int c_apply_gallery_config(void *L) { patch_gallery_config(L); return 0; }
static int c_apply_lua_hooks(void *L) { install_lua_hooks(L); return 0; }

// =============================================================================
// REQ-7: Restore 2020 April Fools' Special Oath Animation (SPECIAL_PROPOSE)
// Active ONLY on test date "20261215" (matches CurrentSTimeDesc("%Y%m%d", true)).
// All 85 entries are standard ("default") ship default skins (no META/IMAS).
// =============================================================================
struct SpecialProposeEntry {
    int skin_id;
    const char *hand_id;
};

static const SpecialProposeEntry kSpecialProposeEntries[] = {
    // "101" - Chest (31 ships)
    {202120, "101"}, // 贝尔法斯特
    {202040, "101"}, // 黛朵
    {202200, "101"}, // 天狼星
    {204030, "101"}, // 胡德
    {207030, "101"}, // 光辉
    {207040, "101"}, // 胜利
    {207050, "101"}, // 可畏
    {205030, "101"}, // 纳尔逊
    {102120, "101"}, // 火奴鲁鲁
    {102130, "101"}, // 圣路易斯
    {107050, "101"}, // 约克城
    {107060, "101"}, // 企业
    {103240, "101"}, // 布莱默顿
    {102260, "101"}, // 里诺
    {303120, "101"}, // 爱宕 (犬)
    {303110, "101"}, // 高雄 (獒)
    {305010, "101"}, // 扶桑 (魟)
    {305020, "101"}, // 山城 (鲼)
    {304020, "101"}, // 比叡 (鲟)
    {307010, "101"}, // 赤城 (凰)
    {307020, "101"}, // 加贺 (鸾, CV)
    {307070, "101"}, // 大凤 (鹩)
    {307050, "101"}, // 翔鹤 (鹬)
    {307060, "101"}, // 瑞鹤 (鹤)
    {403030, "101"}, // 欧根亲王 (萨沃伊亲王)
    {405010, "101"}, // 俾斯麦 (奥德莉亚)
    {407010, "101"}, // 齐柏林伯爵 (海拉伯爵)
    {499010, "101"}, // 罗恩 (艾伯塔)
    {603020, "101"}, // 扎拉 (扎达尔)
    {702030, "101"}, // 恰巴耶夫
    {904010, "101"}, // 敦刻尔克
    // "102" - Barefoot A (21 ships)
    {201230, "102"}, // 吸血鬼
    {201100, "102"}, // 小天鹅
    {201210, "102"}, // 标枪
    {205020, "102"}, // 厌战
    {213010, "102"}, // 黑暗界
    {101260, "102"}, // 埃尔德里奇
    {101350, "102"}, // 贝奇
    {107030, "102"}, // 萨拉托加
    {106010, "102"}, // 长岛
    {301150, "102"}, // 时雨 (栴)
    {301140, "102"}, // 夕立 (椿)
    {301090, "102"}, // 晓 (枫)
    {301490, "102"}, // 江风 (茳)
    {305050, "102"}, // 长门 (鲨)
    {312010, "102"}, // 明石 (茗)
    {401230, "102"}, // Z23 (妮米)
    {401460, "102"}, // Z46 (希露)
    {403040, "102"}, // 德意志 (亚勒玛妮亚)
    {403050, "102"}, // 斯佩伯爵海军上将 (休贝塔伯爵)
    {408020, "102"}, // U-47 (优希娜)
    {502030, "102"}, // 平海
    // "103" - White stockings (14 ships)
    {206030, "103"}, // 独角兽
    {205010, "103"}, // 伊丽莎白女王
    {202080, "103"}, // 谢菲尔德
    {101250, "103"}, // 哈曼
    {101170, "103"}, // 拉菲
    {103060, "103"}, // 波特兰
    {103070, "103"}, // 印第安纳波利斯
    {301330, "103"}, // 如月 (樟)
    {301320, "103"}, // 睦月 (松)
    {301050, "103"}, // 绫波 (柚)
    {301010, "103"}, // 吹雪 (桐)
    {301160, "103"}, // 雪风 (莲)
    {901110, "103"}, // 恶毒
    {701040, "103"}, // 塔什干
    // "104" - Black stockings (12 ships)
    {202030, "104"}, // 阿贾克斯
    {207020, "104"}, // 皇家方舟
    {299020, "104"}, // 君主
    {102080, "104"}, // 圣地亚哥 (圣戴安娜)
    {107090, "104"}, // 埃塞克斯
    {107110, "104"}, // 无畏
    {101440, "104"}, // 库珀
    {102270, "104"}, // 马布尔黑德
    {106550, "104"}, // 卡萨布兰卡
    {403010, "104"}, // 希佩尔海军上将 (芙兰希卡)
    {502020, "104"}, // 宁海
    {999010, "104"}, // 加斯科涅
    // "105" - Barefoot B (7 ships)
    {205060, "105"}, // 威尔士亲王
    {102050, "105"}, // 海伦娜
    {102090, "105"}, // 克利夫兰
    {305110, "105"}, // 三笠 (鲐)
    {304050, "105"}, // 天城 (鳐)
    {405020, "105"}, // 提尔比茨 (阿尔芙莉达)
    {103160, "105"}, // 巴尔的摩
};

static std::string get_april_fools_date(void *L) {
    // Query current server year via pg.TimeMgr.GetInstance():CurrentSTimeDesc("%Y", true)
    // so the April Fools' Easter egg activates automatically on April 1st every year.
    int top = g_lua_gettop(L);
    std::string year;
    g_lua_pushstring(L, "pg");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        g_lua_getfield(L, -1, "TimeMgr");
        if (g_lua_type(L, -1) == LUA_TTABLE) {
            g_lua_getfield(L, -1, "GetInstance");
            if (g_lua_type(L, -1) == LUA_TFUNCTION && g_orig_lua_pcall(L, 0, 1, 0) == 0 && g_lua_type(L, -1) == LUA_TTABLE) {
                int tmIdx = g_lua_gettop(L);
                g_lua_getfield(L, tmIdx, "CurrentSTimeDesc");
                if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                    g_lua_pushvalue(L, tmIdx);
                    g_lua_pushstring(L, "%Y");
                    g_lua_pushboolean(L, 1);
                    if (g_orig_lua_pcall(L, 3, 1, 0) == 0 && g_lua_type(L, -1) == LUA_TSTRING) {
                        const char *y = g_lua_tolstring(L, -1, nullptr);
                        if (y && strlen(y) == 4) {
                            year = y;
                        }
                    }
                }
            }
        }
    }
    g_lua_settop(L, top);
    if (year.empty()) {
        time_t now = time(nullptr);
        struct tm tmBuf{};
        localtime_r(&now, &tmBuf);
        char ybuf[16];
        snprintf(ybuf, sizeof(ybuf), "%04d", tmBuf.tm_year + 1900);
        year = ybuf;
    }
    return year + "0401";
}

static void patch_special_propose(void *L) {
    int top = g_lua_gettop(L);
    std::string targetDate = get_april_fools_date(L);
    // Idempotency check: skip if SPECIAL_PROPOSE[1] already matches targetDate
    g_lua_pushstring(L, "SPECIAL_PROPOSE");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        g_lua_rawgeti(L, -1, 1);
        if (g_lua_type(L, -1) == LUA_TSTRING) {
            const char *cur = g_lua_tolstring(L, -1, nullptr);
            if (cur && targetDate == cur) {
                g_lua_settop(L, top);
                return;
            }
        }
    }
    g_lua_settop(L, top);

    const size_t count = sizeof(kSpecialProposeEntries) / sizeof(kSpecialProposeEntries[0]);
    g_lua_createtable(L, 2, 0);
    g_lua_pushstring(L, targetDate.c_str());
    g_lua_rawseti(L, -2, 1);

    g_lua_createtable(L, static_cast<int>(count), 0);
    for (size_t i = 0; i < count; ++i) {
        g_lua_createtable(L, 2, 0);
        g_lua_pushinteger(L, kSpecialProposeEntries[i].skin_id);
        g_lua_rawseti(L, -2, 1);
        g_lua_pushstring(L, kSpecialProposeEntries[i].hand_id);
        g_lua_rawseti(L, -2, 2);
        g_lua_rawseti(L, -2, static_cast<int>(i + 1));
    }
    g_lua_rawseti(L, -2, 2);
    g_lua_setfield(L, LUA_GLOBALSINDEX, "SPECIAL_PROPOSE");

    LOGI("REQ-7: SPECIAL_PROPOSE armed for %s (%zu April Fools ships, April 1st only)", targetDate.c_str(), count);
    g_lua_settop(L, top);
}

static int c_apply_special_propose(void *L) { patch_special_propose(L); return 0; }

// Fix official ProposeUI bug for handId == "101" (chest ribbon):
// ProposeUI.showProposePanel fades ringCG.alpha 0->1 while ringAnim is disabled
// (intended for normal rings emerging from the ring box), which inadvertently plays
// the full ribbon-wrapped overlay (ring_101) before ringAnim:Play("movein") resets
// ringCG.alpha back to 0 to wait for player drag.
// Fix: keep ring_101's Image disabled until ProposeUI:ringOn() starts "wear"
// (when ringCG.alpha is already 0), and reset handTF CanvasGroup.alpha=1 on pool reuse.
static bool set_ring101_image_enabled(void *L, int ringTfIdx, bool enabled) {
    int top = g_lua_gettop(L);
    bool ok = false;
    g_lua_getfield(L, LUA_GLOBALSINDEX, "typeof");
    g_lua_getfield(L, LUA_GLOBALSINDEX, "Image");
    if (g_lua_type(L, -2) == LUA_TFUNCTION && g_lua_type(L, -1) != LUA_TNIL) {
        if (g_orig_lua_pcall(L, 1, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
            int imgTypeIdx = g_lua_gettop(L);
            g_lua_getfield(L, ringTfIdx, "GetComponent");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushvalue(L, ringTfIdx);
                g_lua_pushvalue(L, imgTypeIdx);
                if (g_orig_lua_pcall(L, 2, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
                    g_lua_pushboolean(L, enabled ? 1 : 0);
                    g_lua_setfield(L, -2, "enabled");
                    ok = true;
                }
            }
        }
    }
    g_lua_settop(L, top);
    return ok;
}

static void reset_hand101_alpha(void *L, int handTfIdx) {
    int top = g_lua_gettop(L);
    g_lua_getfield(L, LUA_GLOBALSINDEX, "typeof");
    g_lua_getfield(L, LUA_GLOBALSINDEX, "CanvasGroup");
    if (g_lua_type(L, -2) == LUA_TFUNCTION && g_lua_type(L, -1) != LUA_TNIL) {
        if (g_orig_lua_pcall(L, 1, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
            int cgTypeIdx = g_lua_gettop(L);
            g_lua_getfield(L, LUA_GLOBALSINDEX, "GetOrAddComponent");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushvalue(L, handTfIdx);
                g_lua_pushvalue(L, cgTypeIdx);
                if (g_orig_lua_pcall(L, 2, 1, 0) == 0 && g_lua_type(L, -1) != LUA_TNIL) {
                    g_lua_pushnumber(L, 1.0);
                    g_lua_setfield(L, -2, "alpha");
                }
            }
        }
    }
    g_lua_settop(L, top);
}

static bool is_special_propose_hand(const char *hid) {
    if (!hid) return false;
    return strcmp(hid, "101") == 0 || strcmp(hid, "102") == 0 ||
           strcmp(hid, "103") == 0 || strcmp(hid, "104") == 0 ||
           strcmp(hid, "105") == 0;
}

static int c_hook_ProposeUI_ringOn(void *L) {
    int nargs = g_lua_gettop(L);
    if (nargs >= 1 && g_lua_type(L, 1) == LUA_TTABLE) {
        int savedTop = g_lua_gettop(L);
        g_lua_getfield(L, 1, "handId");
        const char *hid = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : nullptr;
        bool isSpecial = is_special_propose_hand(hid);
        if (isSpecial) {
            g_lua_getfield(L, 1, "ringTF");
            if (g_lua_type(L, -1) != LUA_TNIL) {
                if (set_ring101_image_enabled(L, g_lua_gettop(L), true)) {
                    LOGI("REQ-7: ProposeHand_%s ring Image re-enabled for wear animation", hid);
                }
            }
        }
        g_lua_settop(L, savedTop);
    }
    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

static int c_hook_ProposeUI_showPainting(void *L) {
    int nargs = g_lua_gettop(L);
    if (nargs >= 1 && g_lua_type(L, 1) == LUA_TTABLE) {
        int savedTop = g_lua_gettop(L);
        g_lua_getfield(L, 1, "handId");
        const char *hid = (g_lua_type(L, -1) == LUA_TSTRING) ? g_lua_tolstring(L, -1, nullptr) : nullptr;
        bool isSpecial = is_special_propose_hand(hid);
        bool is101 = (hid && strcmp(hid, "101") == 0);
        if (isSpecial) {
            g_lua_getfield(L, 1, "ringTF");
            if (g_lua_type(L, -1) != LUA_TNIL) {
                if (set_ring101_image_enabled(L, g_lua_gettop(L), false)) {
                    LOGI("REQ-7: ProposeHand_%s ring Image suppressed prior to wear", hid);
                }
            }
            lua_pop(L, 1);
            if (is101) {
                g_lua_getfield(L, 1, "handTF");
                if (g_lua_type(L, -1) != LUA_TNIL) {
                    reset_hand101_alpha(L, g_lua_gettop(L));
                }
            }
        }
        g_lua_settop(L, savedTop);
    }
    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

static void ensure_proposeui_hooks(void *L) {
    int top = g_lua_gettop(L);
    g_lua_pushstring(L, "ProposeUI");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        int puiIdx = g_lua_gettop(L);
        g_lua_getfield(L, puiIdx, "__al_fix_showPainting");
        if (g_lua_type(L, -1) == LUA_TNIL) {
            lua_pop(L, 1);
            g_lua_getfield(L, puiIdx, "showPainting");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushcclosure(L, &c_hook_ProposeUI_showPainting, 1);
                g_lua_setfield(L, puiIdx, "showPainting");
                g_lua_pushboolean(L, 1);
                g_lua_setfield(L, puiIdx, "__al_fix_showPainting");
                LOGI("REQ-7: Hooked _G.ProposeUI.showPainting for ProposeHand_101");
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }

        g_lua_getfield(L, puiIdx, "__al_fix_ringOn");
        if (g_lua_type(L, -1) == LUA_TNIL) {
            lua_pop(L, 1);
            g_lua_getfield(L, puiIdx, "ringOn");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushcclosure(L, &c_hook_ProposeUI_ringOn, 1);
                g_lua_setfield(L, puiIdx, "ringOn");
                g_lua_pushboolean(L, 1);
                g_lua_setfield(L, puiIdx, "__al_fix_ringOn");
                LOGI("REQ-7: Hooked _G.ProposeUI.ringOn for ProposeHand_101");
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    }
    g_lua_settop(L, top);
}

// =============================================================================
// REQ-8: Ship Fashion Skin Preview (Clean Edition ONLY — auto-disabled if JMBQ is present)
// Restores preview of delisted/hidden skins in ShipFashionView by bypassing
// ShipSkinProxy:InForbiddenSkinListAndHide while keeping InForbiddenSkinListAndShow intact.
// =============================================================================
static bool is_jmbq_present() {
    if (!g_asset_mgr) return false;
    static constexpr const char *kArchs[] = {"arch/arm64_v8a", "arch/x86_64", "arch/x86"};
    for (const char *p : kArchs) {
        AAsset *a = AAssetManager_open(g_asset_mgr, p, AASSET_MODE_UNKNOWN);
        if (a) {
            AAsset_close(a);
            return true;
        }
    }
    return false;
}

static int c_hook_return_false(void *L) {
    g_lua_pushboolean(L, 0);
    return 1;
}

static void ensure_skin_preview_hook(void *L) {
    static bool s_jmbq_logged = false;
    if (is_jmbq_present()) {
        if (!s_jmbq_logged) {
            s_jmbq_logged = true;
            LOGI("REQ-8: JMBQ detected (assets/arch present); skipping skin preview hook to avoid conflict");
        }
        return;
    }
    int top = g_lua_gettop(L);
    g_lua_pushstring(L, "ShipSkinProxy");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        int spIdx = g_lua_gettop(L);
        g_lua_getfield(L, spIdx, "__al_fix_skinPreview");
        if (g_lua_type(L, -1) == LUA_TNIL) {
            lua_pop(L, 1);
            g_lua_getfield(L, spIdx, "InForbiddenSkinListAndHide");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                lua_pop(L, 1);
                g_lua_pushcclosure(L, &c_hook_return_false, 0);
                g_lua_setfield(L, spIdx, "InForbiddenSkinListAndHide");
                g_lua_pushboolean(L, 1);
                g_lua_setfield(L, spIdx, "__al_fix_skinPreview");
                LOGI("REQ-8: Hooked _G.ShipSkinProxy.InForbiddenSkinListAndHide for skin preview (Clean Edition)");
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    }
    g_lua_settop(L, top);
}

static int c_hook_getLoginConfig(void *L) {
    int nargs = g_lua_gettop(L);
    run_protected(L, &c_apply_random_range, "REQ-3");
    run_protected(L, &c_apply_special_propose, "REQ-7");
    run_protected(L, &c_apply_login_deps, "REQ-1-B1");
    run_protected(L, &c_apply_login_config, "REQ-1");
    run_protected(L, &c_apply_gallery_config, "REQ-2");
    run_protected(L, &c_apply_lua_hooks, "REQ-5");

    g_lua_pushvalue(L, lua_upvalueindex(1));
    g_lua_insert(L, 1);
    g_lua_call(L, nargs, LUA_MULTRET);
    return g_lua_gettop(L);
}

static void install_lua_hooks(void *L) {
    int top = g_lua_gettop(L);

    // _G.LoadSpriteAsync
    g_lua_getfield(L, LUA_GLOBALSINDEX, "__al_fix_LoadSpriteAsync");
    if (g_lua_type(L, -1) == LUA_TNIL) {
        lua_pop(L, 1);
        g_lua_getfield(L, LUA_GLOBALSINDEX, "LoadSpriteAsync");
        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
            g_lua_pushcclosure(L, &c_hook_LoadSpriteAsync, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "LoadSpriteAsync");
            g_lua_pushboolean(L, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "__al_fix_LoadSpriteAsync");
            LOGI("REQ-5: Hooked _G.LoadSpriteAsync");
        } else {
            lua_pop(L, 1);
        }
    } else {
        lua_pop(L, 1);
    }

    // _G.LoadSprite
    g_lua_getfield(L, LUA_GLOBALSINDEX, "__al_fix_LoadSprite");
    if (g_lua_type(L, -1) == LUA_TNIL) {
        lua_pop(L, 1);
        g_lua_getfield(L, LUA_GLOBALSINDEX, "LoadSprite");
        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
            g_lua_pushcclosure(L, &c_hook_LoadSprite, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "LoadSprite");
            g_lua_pushboolean(L, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "__al_fix_LoadSprite");
            LOGI("REQ-5: Hooked _G.LoadSprite");
        } else {
            lua_pop(L, 1);
        }
    } else {
        lua_pop(L, 1);
    }

    // PoolMgr.LoadAsset & PoolMgr.GetUI (check both _G.PoolMgr and pg.PoolMgr)
    auto hook_poolmgr_table = [&](int tblIdx, const char *label) {
        g_lua_getfield(L, tblIdx, "__al_fix_LoadAsset");
        if (g_lua_type(L, -1) == LUA_TNIL) {
            lua_pop(L, 1);
            g_lua_getfield(L, tblIdx, "LoadAsset");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushcclosure(L, &c_hook_PoolMgr_LoadAsset, 1);
                g_lua_setfield(L, tblIdx, "LoadAsset");
                g_lua_pushboolean(L, 1);
                g_lua_setfield(L, tblIdx, "__al_fix_LoadAsset");
                LOGI("REQ-5: Hooked %s.LoadAsset", label);
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    };
    g_lua_pushstring(L, "PoolMgr");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        hook_poolmgr_table(g_lua_gettop(L), "_G.PoolMgr");
    }
    lua_pop(L, 1);

    g_lua_pushstring(L, "pg");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        g_lua_pushstring(L, "PoolMgr");
        g_lua_rawget(L, -2);
        if (g_lua_type(L, -1) == LUA_TTABLE) {
            hook_poolmgr_table(g_lua_gettop(L), "pg.PoolMgr");
        }
        lua_pop(L, 1);
    }
    lua_pop(L, 1);

    // _G.getLoginConfig
    g_lua_getfield(L, LUA_GLOBALSINDEX, "__al_fix_getLoginConfig");
    if (g_lua_type(L, -1) == LUA_TNIL) {
        lua_pop(L, 1);
        g_lua_getfield(L, LUA_GLOBALSINDEX, "getLoginConfig");
        if (g_lua_type(L, -1) == LUA_TFUNCTION) {
            g_lua_pushcclosure(L, &c_hook_getLoginConfig, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "getLoginConfig");
            g_lua_pushboolean(L, 1);
            g_lua_setfield(L, LUA_GLOBALSINDEX, "__al_fix_getLoginConfig");
            LOGI("Wrapped _G.getLoginConfig for lazy re-assertion");
        } else {
            lua_pop(L, 1);
        }
    } else {
        lua_pop(L, 1);
    }

    // _G.LoginScene.didEnter (hide bottom black bar, 4-line notice, age badge, filing icon, criware)
    g_lua_pushstring(L, "LoginScene");
    g_lua_rawget(L, LUA_GLOBALSINDEX);
    if (g_lua_type(L, -1) == LUA_TTABLE) {
        int lsIdx = g_lua_gettop(L);
        g_lua_getfield(L, lsIdx, "__al_fix_didEnter");
        if (g_lua_type(L, -1) == LUA_TNIL) {
            lua_pop(L, 1);
            g_lua_getfield(L, lsIdx, "didEnter");
            if (g_lua_type(L, -1) == LUA_TFUNCTION) {
                g_lua_pushcclosure(L, &c_hook_LoginScene_didEnter, 1);
                g_lua_setfield(L, lsIdx, "didEnter");
                g_lua_pushboolean(L, 1);
                g_lua_setfield(L, lsIdx, "__al_fix_didEnter");
                LOGI("Hooked _G.LoginScene.didEnter for clean login screen");
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    }
    lua_pop(L, 1);

    // _G.ProposeUI.{showPainting, ringOn} for ProposeHand_101 ribbon visibility lifecycle
    ensure_proposeui_hooks(L);

    // _G.ShipSkinProxy.InForbiddenSkinListAndHide for skin preview (Clean Edition only)
    ensure_skin_preview_hook(L);

    g_hooks_installed_lua = true;
    g_lua_settop(L, top);
}

// =============================================================================
// VM readiness probe & native Lua C API injection trigger
// =============================================================================
static void try_inject_lua(void *L) {
    if (!L || L == g_injected_L) return;
    if (!apis_ready()) return;

    ++g_probe_counter;

    bool expected = false;
    if (!g_in_inject.compare_exchange_strong(expected, true)) return;

    int savedTop = g_lua_gettop(L);
    bool ready = has_global_raw(L, "pg") &&
                 has_global_raw(L, "HXSet") &&
                 has_global_raw(L, "getLoginConfig") &&
                 has_global_raw(L, "LoadSpriteAsync");

    if (ready) {
        LOGI("Lua VM ready (L=%p, probe=%d)! Installing protected hooks (REQ-1/2/3/5)...", L, g_probe_counter);
        g_injected_L = L;
        g_deps_preloaded = false;
        g_hooks_installed_lua = false;
        g_fanhx_cache.clear();

        run_protected(L, &c_apply_random_range, "REQ-3");
        run_protected(L, &c_apply_special_propose, "REQ-7");
        run_protected(L, &c_apply_lua_hooks, "REQ-5");
        run_protected(L, &c_apply_login_deps, "REQ-1-B1");
        run_protected(L, &c_apply_login_config, "REQ-1");
        run_protected(L, &c_apply_gallery_config, "REQ-2");

        LOGI("REQ-5 status: anti_harmony_active=%d (21 static FanHX loadingbg entries ready)",
             is_anti_harmony_active(L) ? 1 : 0);
        LOGI("AzurLane CN 9.8.3 native Lua C API hooks installed successfully!");
        g_lua_settop(L, savedTop);
    }

    g_in_inject.store(false);
}

static int hook_lua_pcall(void *L, int nargs, int nresults, int errfunc) {
    int ret = g_orig_lua_pcall(L, nargs, nresults, errfunc);
    if (ret == 0 && L != g_injected_L) {
        try_inject_lua(L);
    }
    return ret;
}

static int hook_tolua_loadbuffer(void *L, const char *buff, int sz, const char *name) {
    // Do NOT inject inside tolua_loadbuffer (runs mid-require while module loader is active)
    return g_orig_tolua_loadbuffer(L, buff, sz, name);
}

static void *my_dlsym(void *handle, const char *symbol) {
    void *res = g_orig_dlsym(handle, symbol);
    if (!symbol || !res) return res;

    if (strcmp(symbol, "lua_pcall") == 0) {
        g_tolua_handle = handle;
        g_orig_lua_pcall = reinterpret_cast<fn_lua_pcall_t>(res);
        resolve_missing_lua_apis(handle);
        LOGI("Intercepted dlsym('lua_pcall') -> %p (tolua handle=%p)", res, handle);
        return reinterpret_cast<void *>(&hook_lua_pcall);
    }
    if (strcmp(symbol, "tolua_loadbuffer") == 0) {
        g_tolua_handle = handle;
        g_orig_tolua_loadbuffer = reinterpret_cast<fn_tolua_loadbuffer_t>(res);
        resolve_missing_lua_apis(handle);
        LOGI("Intercepted dlsym('tolua_loadbuffer') -> %p (tolua handle=%p)", res, handle);
        return reinterpret_cast<void *>(&hook_tolua_loadbuffer);
    }
    if (strcmp(symbol, "luaL_loadbuffer") == 0) {
        g_tolua_handle = handle;
        g_orig_luaL_loadbuffer = reinterpret_cast<fn_luaL_loadbuffer_t>(res);
        resolve_missing_lua_apis(handle);
        LOGI("Observed dlsym('luaL_loadbuffer') -> %p", res);
    }
    return res;
}

// =============================================================================
// Minimal zero-dependency ELF DT_JMPREL GOT hook for libil2cpp.so -> dlsym
// =============================================================================
static bool patch_got_slot(void **slot, void *replacement, void **orig_out) {
    // Ensure dynamic linker has finished initial GOT relocation before patching
    if (!slot || *slot == nullptr) return false;
    if (*slot == replacement) return true;

    uintptr_t page_size = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
    uintptr_t page_start = reinterpret_cast<uintptr_t>(slot) & ~(page_size - 1);

    if (mprotect(reinterpret_cast<void *>(page_start), page_size, PROT_READ | PROT_WRITE) != 0) {
        return false;
    }
    if (orig_out && !*orig_out) {
        *orig_out = *slot;
    }
    *slot = replacement;
    return true;
}

struct GotHookEntry {
    const char *sym;
    void *replacement;
    void **orig_out;
    bool patched;
};

struct BatchHookCtx {
    const char *target_lib;
    GotHookEntry *entries;
    size_t count;
};

static int phdr_batch_callback(struct dl_phdr_info *info, size_t /*size*/, void *data) {
    auto *ctx = reinterpret_cast<BatchHookCtx *>(data);
    if (!info->dlpi_name || strstr(info->dlpi_name, ctx->target_lib) == nullptr) return 0;

    uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);
    const Elf_Dyn *dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const Elf_Dyn *>(base + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const Elf_Sym *symtab = nullptr;
    const char *strtab = nullptr;
    uintptr_t jmprel = 0;
    size_t pltrelsz = 0;
    int pltrel_type = 0;

    for (const Elf_Dyn *d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:   symtab = reinterpret_cast<const Elf_Sym *>(d->d_un.d_ptr < base ? base + d->d_un.d_ptr : d->d_un.d_ptr); break;
            case DT_STRTAB:   strtab = reinterpret_cast<const char *>(d->d_un.d_ptr < base ? base + d->d_un.d_ptr : d->d_un.d_ptr); break;
            case DT_JMPREL:   jmprel = (d->d_un.d_ptr < base ? base + d->d_un.d_ptr : d->d_un.d_ptr); break;
            case DT_PLTRELSZ: pltrelsz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_PLTREL:   pltrel_type = static_cast<int>(d->d_un.d_val); break;
            default: break;
        }
    }
    if (!symtab || !strtab || !jmprel || !pltrelsz) return 0;

    auto try_patch_sym = [&](const char *sname, uintptr_t r_offset) {
        for (size_t e = 0; e < ctx->count; ++e) {
            if (!ctx->entries[e].patched && strcmp(sname, ctx->entries[e].sym) == 0) {
                auto **slot = reinterpret_cast<void **>(base + r_offset);
                if (patch_got_slot(slot, ctx->entries[e].replacement, ctx->entries[e].orig_out)) {
                    LOGI("Hooked %s PLT/GOT[%s] at %p (orig=%p)", info->dlpi_name, sname, slot, *ctx->entries[e].orig_out);
                    ctx->entries[e].patched = true;
                }
            }
        }
    };

    if (pltrel_type == DT_RELA) {
        size_t count = pltrelsz / sizeof(Elf_Rela);
        const auto *relas = reinterpret_cast<const Elf_Rela *>(jmprel);
        for (size_t i = 0; i < count; ++i) {
            uint32_t sym_idx = static_cast<uint32_t>(ELF_R_SYM(relas[i].r_info));
            try_patch_sym(strtab + symtab[sym_idx].st_name, relas[i].r_offset);
        }
    } else if (pltrel_type == DT_REL) {
        size_t count = pltrelsz / sizeof(Elf_Rel);
        const auto *rels = reinterpret_cast<const Elf_Rel *>(jmprel);
        for (size_t i = 0; i < count; ++i) {
            uint32_t sym_idx = static_cast<uint32_t>(ELF_R_SYM(rels[i].r_info));
            try_patch_sym(strtab + symtab[sym_idx].st_name, rels[i].r_offset);
        }
    }
    return 1;
}

// =============================================================================
// REQ-1 Native Manifest Redirection (libunity.so PLT/GOT only!)
//
// Why libunity.so only:
//   - BundleWizard.VerifyResources runs in libil2cpp.so (C# FileStream -> libc
//     open/stat) and hashes the untouched original AssetBundles/dependencies,
//     passing MD5 verification with ZERO update/repair popups.
//   - Unity's AssetBundle.LoadFromFile runs in libunity.so (C++ File::Open ->
//     libunity.so PLT open/fopen/stat/lstat/access). Redirecting ONLY
//     libunity.so to AssetBundles/dependencies_patched lets ResourceMgr load
//     our patched AssetBundleManifest (with effect/loginbgjp_261119 &
//     newloading/loading_06,07,09) cleanly across arm64-v8a, x86_64, and x86!
// =============================================================================
using fn_open_t   = int (*)(const char *path, int flags, ...);
using fn_fopen_t  = FILE *(*)(const char *path, const char *mode);
using fn_stat_t   = int (*)(const char *path, struct stat *buf);
using fn_lstat_t  = int (*)(const char *path, struct stat *buf);
using fn_access_t = int (*)(const char *path, int mode);

static fn_open_t   g_orig_unity_open   = nullptr;
static fn_fopen_t  g_orig_unity_fopen  = nullptr;
static fn_stat_t   g_orig_unity_stat   = nullptr;
static fn_lstat_t  g_orig_unity_lstat  = nullptr;
static fn_access_t g_orig_unity_access = nullptr;

// =============================================================================
// Dynamic UnityFS v8 / SerializedFile v22 Patcher for AssetBundles/dependencies
//
// Automatically patches ANY official hotfixed AssetBundles/dependencies on-device
// (~30ms, cached via dependencies_patched.meta) so added overlay bundles
// (newloading/loading_06,07,09 and effect/loginbgjp_261119) survive official
// hotfixes indefinitely without ever touching the original dependencies file.
// =============================================================================
static std::mutex g_dep_patch_mutex;

static bool lz4_decompress_block(const uint8_t *src, size_t srcLen, uint8_t *dst, size_t dstLen) {
    size_t ip = 0, op = 0;
    while (ip < srcLen) {
        uint8_t token = src[ip++];
        size_t litLen = token >> 4;
        if (litLen == 15) {
            while (ip < srcLen) {
                uint8_t b = src[ip++];
                litLen += b;
                if (b != 255) break;
            }
        }
        if (ip + litLen > srcLen || op + litLen > dstLen) return false;
        if (litLen > 0) {
            memcpy(dst + op, src + ip, litLen);
            ip += litLen;
            op += litLen;
        }
        if (ip >= srcLen) break;
        if (ip + 2 > srcLen) return false;
        uint16_t offset = static_cast<uint16_t>(src[ip]) | (static_cast<uint16_t>(src[ip + 1]) << 8);
        ip += 2;
        if (offset == 0 || offset > op) return false;
        size_t matchLen = (token & 0x0F) + 4;
        if ((token & 0x0F) == 15) {
            while (ip < srcLen) {
                uint8_t b = src[ip++];
                matchLen += b;
                if (b != 255) break;
            }
        }
        if (op + matchLen > dstLen) return false;
        size_t mpos = op - offset;
        for (size_t i = 0; i < matchLen; ++i) {
            dst[op++] = dst[mpos++];
        }
    }
    return op == dstLen;
}

static inline uint16_t r_be16(const uint8_t *p) { return (static_cast<uint16_t>(p[0]) << 8) | p[1]; }
static inline uint32_t r_be32(const uint8_t *p) { return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) | (static_cast<uint32_t>(p[2]) << 8) | p[3]; }
static inline uint64_t r_be64(const uint8_t *p) { return (static_cast<uint64_t>(r_be32(p)) << 32) | r_be32(p + 4); }
static inline uint32_t r_le32(const uint8_t *p) { return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) | (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24); }
static inline uint64_t r_le64(const uint8_t *p) { return static_cast<uint64_t>(r_le32(p)) | (static_cast<uint64_t>(r_le32(p + 4)) << 32); }

static inline void w_be16(std::vector<uint8_t> &v, uint16_t x) { v.push_back((x >> 8) & 0xFF); v.push_back(x & 0xFF); }
static inline void w_be32(std::vector<uint8_t> &v, uint32_t x) { v.push_back((x >> 24) & 0xFF); v.push_back((x >> 16) & 0xFF); v.push_back((x >> 8) & 0xFF); v.push_back(x & 0xFF); }
static inline void w_be64(std::vector<uint8_t> &v, uint64_t x) { w_be32(v, static_cast<uint32_t>(x >> 32)); w_be32(v, static_cast<uint32_t>(x & 0xFFFFFFFFULL)); }
static inline void p_be64(uint8_t *p, uint64_t x) { for (int i = 7; i >= 0; --i) { p[i] = x & 0xFF; x >>= 8; } }
static inline void p_le32(uint8_t *p, uint32_t x) { p[0] = x & 0xFF; p[1] = (x >> 8) & 0xFF; p[2] = (x >> 16) & 0xFF; p[3] = (x >> 24) & 0xFF; }
static inline void p_le64(uint8_t *p, uint64_t x) { p_le32(p, static_cast<uint32_t>(x & 0xFFFFFFFFULL)); p_le32(p + 4, static_cast<uint32_t>(x >> 32)); }

static inline void w_le32(std::vector<uint8_t> &v, uint32_t x) {
    v.push_back(x & 0xFF); v.push_back((x >> 8) & 0xFF); v.push_back((x >> 16) & 0xFF); v.push_back((x >> 24) & 0xFF);
}
static inline void w_unity_str(std::vector<uint8_t> &v, const char *s) {
    uint32_t sl = static_cast<uint32_t>(strlen(s));
    w_le32(v, sl);
    v.insert(v.end(), reinterpret_cast<const uint8_t *>(s), reinterpret_cast<const uint8_t *>(s) + sl);
    while (v.size() & 3) v.push_back(0);
}

static bool dynamic_patch_dependencies(const char *origPath, const std::string &patchedPath, const std::string &metaPath, long long origSize) {
    // Read original dependencies file
    FILE *fp = ::fopen(origPath, "rb");
    if (!fp) { LOGW("REQ-1/4: fail step 0a (fopen orig=%s)", origPath); return false; }
    std::vector<uint8_t> raw(static_cast<size_t>(origSize));
    size_t nr = fread(raw.data(), 1, raw.size(), fp);
    fclose(fp);
    if (nr != raw.size() || raw.size() < 64) { LOGW("REQ-1/4: fail step 0b (nr=%zu expected=%zu)", nr, raw.size()); return false; }

    // 1. Parse UnityFS header
    auto read_cstr = [&](size_t &pos, std::string &out) -> bool {
        size_t s = pos;
        while (pos < raw.size() && raw[pos] != 0) ++pos;
        if (pos >= raw.size()) return false;
        out.assign(reinterpret_cast<const char *>(raw.data() + s), pos - s);
        ++pos;
        return true;
    };
    size_t pos = 0;
    std::string sig, uv_p, uv_r;
    if (!read_cstr(pos, sig) || sig != "UnityFS") { LOGW("REQ-1/4: fail step 1 (sig)"); return false; }
    if (pos + 4 > raw.size()) return false;
    uint32_t fsVer = r_be32(raw.data() + pos); pos += 4;
    if (!read_cstr(pos, uv_p) || !read_cstr(pos, uv_r)) { LOGW("REQ-1/4: fail step 1b"); return false; }
    if (pos + 20 > raw.size()) return false;
    uint64_t fsize = r_be64(raw.data() + pos); pos += 8;
    uint32_t c_bi  = r_be32(raw.data() + pos); pos += 4;
    uint32_t u_bi  = r_be32(raw.data() + pos); pos += 4;
    uint32_t flags = r_be32(raw.data() + pos); pos += 4;
    if (fsize > raw.size()) { LOGW("REQ-1/4: fail step 1c fsize=%llu raw=%zu", (unsigned long long)fsize, raw.size()); return false; }
    if (fsVer >= 7) pos = (pos + 15) & ~static_cast<size_t>(15);

    // 2. Decompress blocksInfo
    bool biAtEnd = (flags & 0x80) != 0;
    uint32_t biComp = flags & 0x3F;
    size_t biOff = biAtEnd ? (raw.size() - c_bi) : pos;
    size_t dataOff = biAtEnd ? pos : (pos + c_bi);
    if ((flags & 0x200) != 0) dataOff = (dataOff + 15) & ~static_cast<size_t>(15);
    if (biOff + c_bi > raw.size()) { LOGW("REQ-1/4: fail step 2a"); return false; }
    std::vector<uint8_t> bi(u_bi);
    if (biComp == 0) {
        if (c_bi != u_bi) return false;
        memcpy(bi.data(), raw.data() + biOff, u_bi);
    } else if (biComp == 2 || biComp == 3) {
        if (!lz4_decompress_block(raw.data() + biOff, c_bi, bi.data(), u_bi)) { LOGW("REQ-1/4: fail step 2b (bi lz4)"); return false; }
    } else {
        LOGW("REQ-1/4: fail step 2c (biComp=%u)", biComp);
        return false;
    }

    // 3. Parse blocks & nodes
    if (bi.size() < 24) return false;
    size_t bp = 16; // skip uncompressedDataHash
    uint32_t blockCnt = r_be32(bi.data() + bp); bp += 4;
    struct BlockInfo { uint32_t uSz, cSz; uint16_t bFlags; };
    std::vector<BlockInfo> blocks(blockCnt);
    uint64_t totalUncomp = 0;
    for (uint32_t i = 0; i < blockCnt; ++i) {
        if (bp + 10 > bi.size()) return false;
        blocks[i].uSz = r_be32(bi.data() + bp);
        blocks[i].cSz = r_be32(bi.data() + bp + 4);
        blocks[i].bFlags = r_be16(bi.data() + bp + 8);
        bp += 10;
        totalUncomp += blocks[i].uSz;
    }
    if (bp + 4 > bi.size()) return false;
    uint32_t nodeCnt = r_be32(bi.data() + bp); bp += 4;
    if (nodeCnt < 1 || bp + 21 > bi.size()) return false;
    uint64_t nodeOff = r_be64(bi.data() + bp);
    uint64_t nodeSz  = r_be64(bi.data() + bp + 8);
    bp += 20;
    size_t ns = bp;
    while (bp < bi.size() && bi[bp] != 0) ++bp;
    if (bp >= bi.size()) return false;
    std::string cabName(reinterpret_cast<const char *>(bi.data() + ns), bp - ns);
    if (nodeOff != 0 || nodeSz != totalUncomp || totalUncomp < 1000000 || totalUncomp > 128ULL * 1024 * 1024) {
        LOGW("REQ-1/4: fail step 3 (nodeOff=%llu nodeSz=%llu total=%llu)", (unsigned long long)nodeOff, (unsigned long long)nodeSz, (unsigned long long)totalUncomp);
        return false;
    }

    // 4. Decompress all blocks into sfBytes
    std::vector<uint8_t> sfBytes(static_cast<size_t>(totalUncomp));
    size_t srcP = dataOff, dstP = 0;
    for (size_t biIdx = 0; biIdx < blocks.size(); ++biIdx) {
        const auto &blk = blocks[biIdx];
        if (srcP + blk.cSz > raw.size() || dstP + blk.uSz > sfBytes.size()) {
            LOGW("REQ-1/4: fail step 4a (blk=%zu srcP=%zu cSz=%u dstP=%zu uSz=%u)", biIdx, srcP, blk.cSz, dstP, blk.uSz);
            return false;
        }
        uint16_t comp = blk.bFlags & 0x3F;
        if (comp == 0) {
            if (blk.cSz != blk.uSz) { LOGW("REQ-1/4: fail step 4b (blk=%zu)", biIdx); return false; }
            memcpy(sfBytes.data() + dstP, raw.data() + srcP, blk.uSz);
        } else if (comp == 2 || comp == 3) {
            if (!lz4_decompress_block(raw.data() + srcP, blk.cSz, sfBytes.data() + dstP, blk.uSz)) {
                LOGW("REQ-1/4: fail step 4c (blk=%zu lz4 comp=%u cSz=%u uSz=%u)", biIdx, comp, blk.cSz, blk.uSz);
                return false;
            }
        } else {
            LOGW("REQ-1/4: fail step 4d (blk=%zu unsupported comp=%u)", biIdx, comp);
            return false;
        }
        srcP += blk.cSz;
        dstP += blk.uSz;
    }

    // 5. Parse SerializedFile v22 header & locate MonoBehaviour object entry
    if (sfBytes.size() < 48) { LOGW("REQ-1/4: fail step 5z"); return false; }
    uint32_t sfVer = r_be32(sfBytes.data() + 8);
    if (sfVer != 22) { LOGW("REQ-1/4: fail step 5v (sfVer=%u)", sfVer); return false; }
    uint64_t sfFileSz = r_be64(sfBytes.data() + 24);
    uint64_t sfDataOff = r_be64(sfBytes.data() + 32);
    if (sfFileSz != sfBytes.size() || sfDataOff < 64 || sfDataOff >= sfBytes.size()) {
        LOGW("REQ-1/4: fail step 5a (sfVer=%u sfFileSz=%llu actual=%zu dOff=%llu)", sfVer, (unsigned long long)sfFileSz, sfBytes.size(), (unsigned long long)sfDataOff);
        return false;
    }

    // Locate MonoBehaviour object entry (24B: int64 pid, uint64 byte_start, uint32 byte_size, int32 type_idx)
    size_t mbMetaOff = 0;
    uint64_t mbByteStart = 0;
    uint32_t mbByteSize = 0;
    for (size_t off = 48; off + 24 <= sfDataOff; off += 4) {
        uint64_t bs = r_le64(sfBytes.data() + off + 8);
        uint32_t sz = r_le32(sfBytes.data() + off + 16);
        uint32_t ti = r_le32(sfBytes.data() + off + 20);
        if (ti < 16 && sz > 1000000 && sfDataOff + bs + sz <= sfBytes.size()) {
            // Confirm MonoBehaviour header has m_Name == "dependencies" at +28
            size_t absOff = static_cast<size_t>(sfDataOff + bs);
            if (absOff + 48 < sfBytes.size() && r_le32(sfBytes.data() + absOff + 28) == 12 &&
                memcmp(sfBytes.data() + absOff + 32, "dependencies", 12) == 0) {
                mbMetaOff = off;
                mbByteStart = bs;
                mbByteSize = sz;
                break;
            }
        }
    }
    if (mbMetaOff == 0) { LOGW("REQ-1/4: fail step 5b (mbMetaOff not found)"); return false; }

    // 6. Scan m_Keys inside MonoBehaviour (count at absOff + 44)
    size_t mbAbs = static_cast<size_t>(sfDataOff + mbByteStart);
    size_t mbEnd = mbAbs + mbByteSize;
    uint32_t kcnt = r_le32(sfBytes.data() + mbAbs + 44);
    size_t kp = mbAbs + 48;
    std::unordered_set<std::string> existingKeys;
    existingKeys.reserve(kcnt + 8);
    for (uint32_t i = 0; i < kcnt; ++i) {
        if (kp + 4 > mbEnd) return false;
        uint32_t sl = r_le32(sfBytes.data() + kp); kp += 4;
        if (kp + sl > mbEnd) return false;
        if (sl <= 64) {
            const char *ks = reinterpret_cast<const char *>(sfBytes.data() + kp);
            if (strncmp(ks, "newloading/", 11) == 0 || strncmp(ks, "effect/loginbgjp_", 17) == 0) {
                existingKeys.emplace(ks, sl);
            }
        }
        kp += (sl + 3) & ~static_cast<size_t>(3);
    }
    size_t keysEnd = kp;
    if (keysEnd + 4 > mbEnd || r_le32(sfBytes.data() + keysEnd) != kcnt) {
        LOGW("REQ-1/4: fail step 6 (keysEnd=%zu mbEnd=%zu kcnt=%u)", keysEnd, mbEnd, kcnt);
        return false;
    }

    // 7. Determine which overlay entries exist on disk and are missing from m_Keys
    std::string abDir(origPath);
    size_t slash = abDir.rfind('/');
    if (slash == std::string::npos) return false;
    abDir.resize(slash);

    struct OverlayEntry {
        const char *key;
        uint32_t crc;
        const char *hash;
        const char *dep1;
        const char *dep2;
    };
    static constexpr OverlayEntry kOverlays[] = {
        {"effect/loginbgjp_261119", 2910276762U, "2b56f1c76c9b2d61b64c94d3233bd3a5", "custom_builtin", "ui/loginui2_atlas"},
        {"newloading/loading_06",    559520004U, "db50fae17cb6294c56034daa0f499143", "custom_builtin", nullptr},
        {"newloading/loading_07",   3123688651U, "2eb3bc5e6c6259120a4bc4de97b8f614", "custom_builtin", nullptr},
        {"newloading/loading_09",   3064961016U, "107a613ada6d5c4fa4c07fd892385fb5", "custom_builtin", nullptr},
    };

    std::vector<uint8_t> addKeys;
    std::vector<uint8_t> addVals;
    uint32_t added = 0;
    for (const auto &ov : kOverlays) {
        if (existingKeys.count(ov.key)) continue;
        std::string diskFile = abDir + "/" + ov.key;
        if (::access(diskFile.c_str(), R_OK) != 0) continue;

        w_unity_str(addKeys, ov.key);

        std::string fname = std::string("../AssetBundles/android/") + ov.key;
        w_unity_str(addVals, fname.c_str());
        w_le32(addVals, ov.crc);
        w_unity_str(addVals, ov.hash);
        uint32_t dcnt = ov.dep2 ? 2 : 1;
        w_le32(addVals, dcnt);
        w_unity_str(addVals, ov.dep1);
        if (ov.dep2) w_unity_str(addVals, ov.dep2);
        ++added;
    }
    if (added == 0) { LOGW("REQ-1/4: fail step 7 (added=0, abDir=%s)", abDir.c_str()); return false; }

    // 8. Rebuild SerializedFile with inserted keys and appended values
    size_t newMbSize = mbByteSize + addKeys.size() + addVals.size();
    size_t oldMbPaddedEnd = (mbEnd + 7) & ~static_cast<size_t>(7);
    size_t newMbPaddedEnd = (mbAbs + newMbSize + 7) & ~static_cast<size_t>(7);
    size_t tailOff = oldMbPaddedEnd;
    size_t tailLen = (tailOff <= sfBytes.size()) ? (sfBytes.size() - tailOff) : 0;
    size_t deltaPadded = newMbPaddedEnd - oldMbPaddedEnd;

    std::vector<uint8_t> newSf;
    newSf.reserve(sfBytes.size() + deltaPadded + 64);
    // [0 .. keysEnd)
    newSf.insert(newSf.end(), sfBytes.begin(), sfBytes.begin() + keysEnd);
    // Inserted keys
    newSf.insert(newSf.end(), addKeys.begin(), addKeys.end());
    // [keysEnd .. mbEnd)
    newSf.insert(newSf.end(), sfBytes.begin() + keysEnd, sfBytes.begin() + mbEnd);
    // Appended values
    newSf.insert(newSf.end(), addVals.begin(), addVals.end());
    // 8-byte alignment padding before trailing objects (MonoScript)
    while (newSf.size() < newMbPaddedEnd) newSf.push_back(0);
    // Trailing objects
    if (tailLen > 0) {
        newSf.insert(newSf.end(), sfBytes.begin() + tailOff, sfBytes.end());
    }

    // Patch kcnt, vcnt, MonoBehaviour byte_size, trailing object byte_start, and SF file_size
    p_le32(newSf.data() + mbAbs + 44, kcnt + added);
    p_le32(newSf.data() + keysEnd + addKeys.size(), kcnt + added);
    p_le32(newSf.data() + mbMetaOff + 16, static_cast<uint32_t>(newMbSize));
    // Shift trailing MonoScript object entry right after mbMetaOff (if present)
    if (mbMetaOff + 48 <= sfDataOff) {
        uint64_t nextBs = r_le64(newSf.data() + mbMetaOff + 24 + 8);
        uint32_t nextSz = r_le32(newSf.data() + mbMetaOff + 24 + 16);
        if (nextBs > mbByteStart && sfDataOff + nextBs + nextSz <= sfBytes.size()) {
            p_le64(newSf.data() + mbMetaOff + 24 + 8, nextBs + deltaPadded);
        }
    }
    p_be64(newSf.data() + 24, static_cast<uint64_t>(newSf.size()));

    // 9. Wrap in uncompressed UnityFS v8 (flags = 0xC0, blocksInfo at end)
    std::vector<uint8_t> newBi;
    newBi.insert(newBi.end(), 16, 0); // hash
    w_be32(newBi, 1); // 1 block
    w_be32(newBi, static_cast<uint32_t>(newSf.size()));
    w_be32(newBi, static_cast<uint32_t>(newSf.size()));
    w_be16(newBi, 0); // uncompressed
    w_be32(newBi, 1); // 1 node
    w_be64(newBi, 0);
    w_be64(newBi, static_cast<uint64_t>(newSf.size()));
    w_be32(newBi, 4);
    newBi.insert(newBi.end(), cabName.begin(), cabName.end());
    newBi.push_back(0);

    std::vector<uint8_t> hdr;
    const char *s1 = "UnityFS";
    hdr.insert(hdr.end(), s1, s1 + 8);
    w_be32(hdr, 8);
    hdr.insert(hdr.end(), uv_p.begin(), uv_p.end()); hdr.push_back(0);
    hdr.insert(hdr.end(), uv_r.begin(), uv_r.end()); hdr.push_back(0);
    size_t hdrBaseLen = hdr.size() + 20;
    size_t hdrPad = (16 - (hdrBaseLen % 16)) % 16;
    uint64_t outTotal = hdrBaseLen + hdrPad + newSf.size() + newBi.size();
    w_be64(hdr, outTotal);
    w_be32(hdr, static_cast<uint32_t>(newBi.size()));
    w_be32(hdr, static_cast<uint32_t>(newBi.size()));
    w_be32(hdr, 0xC0);
    hdr.insert(hdr.end(), hdrPad, 0);

    // Write directly to patchedPath (on Android 16 FUSE, rename() over a shell-owned file can fail with EACCES
    // whereas fopen("wb") succeeds on 0666 files; also write to app-owned file if not existing).
    FILE *of = ::fopen(patchedPath.c_str(), "wb");
    if (!of) {
        ::unlink(patchedPath.c_str());
        of = ::fopen(patchedPath.c_str(), "wb");
    }
    if (!of) {
        LOGW("REQ-1/4: fail step 9a (fopen %s)", patchedPath.c_str());
        return false;
    }
    bool wOk = (fwrite(hdr.data(), 1, hdr.size(), of) == hdr.size()) &&
               (fwrite(newSf.data(), 1, newSf.size(), of) == newSf.size()) &&
               (fwrite(newBi.data(), 1, newBi.size(), of) == newBi.size());
    fclose(of);
    if (!wOk) {
        LOGW("REQ-1/4: fail step 9b (fwrite)");
        return false;
    }

    FILE *mf = ::fopen(metaPath.c_str(), "wb");
    if (mf) {
        fprintf(mf, "%lld", origSize);
        fclose(mf);
    }
    LOGI("REQ-1/4: Dynamically patched dependencies (%lld B -> %llu B, +%u entries)",
         origSize, static_cast<unsigned long long>(outTotal), added);
    return true;
}

static const char *maybe_redirect_dependencies(const char *path, std::string &buf, bool isReadOpen) {
    if (!path) return path;
    static constexpr const char kSuffix[] = "/AssetBundles/dependencies";
    static constexpr size_t kSuffixLen = sizeof(kSuffix) - 1;
    size_t len = strlen(path);
    if (len < kSuffixLen) return path;
    if (memcmp(path + len - kSuffixLen, kSuffix, kSuffixLen) != 0) return path;

    buf.assign(path, len);
    buf += "_patched";
    std::string metaPath = buf + ".meta";

    struct stat origSt{};
    if (::stat(path, &origSt) != 0 || origSt.st_size <= 0) {
        return path;
    }
    long long origSize = static_cast<long long>(origSt.st_size);

    bool needRebuild = (::access(buf.c_str(), R_OK) != 0);
    if (!needRebuild) {
        FILE *mf = ::fopen(metaPath.c_str(), "r");
        if (mf) {
            long long expectedOrigSize = -1;
            int nread = fscanf(mf, "%lld", &expectedOrigSize);
            fclose(mf);
            if (nread != 1 || expectedOrigSize != origSize) {
                needRebuild = true;
            }
        } else {
            needRebuild = true;
        }
    }

    if (needRebuild) {
        std::lock_guard<std::mutex> lk(g_dep_patch_mutex);
        // Double-check after acquiring lock
        bool stillNeeded = (::access(buf.c_str(), R_OK) != 0);
        if (!stillNeeded) {
            FILE *mf = ::fopen(metaPath.c_str(), "r");
            long long expectedOrigSize = -1;
            if (!mf || fscanf(mf, "%lld", &expectedOrigSize) != 1 || expectedOrigSize != origSize) {
                stillNeeded = true;
            }
            if (mf) fclose(mf);
        }
        if (stillNeeded) {
            static std::atomic<bool> patchFailed{false};
            if (patchFailed.load()) return path;
            if (!dynamic_patch_dependencies(path, buf, metaPath, origSize)) {
                patchFailed.store(true);
                LOGW("REQ-1/4: Dynamic dependencies patch failed (origSize=%lld); using original", origSize);
                return path;
            }
        }
    }

    if (isReadOpen) {
        g_manifest_redirected.store(true);
        static std::atomic<bool> redirLogged{false};
        if (!redirLogged.exchange(true)) {
            LOGI("REQ-1/4: Redirecting libunity.so manifest read -> %s", buf.c_str());
        }
    }
    return buf.c_str();
}

static int hook_unity_open(const char *path, int flags, ...) {
    mode_t mode = 0;
    bool hasMode = (flags & (O_CREAT | O_TMPFILE)) != 0;
    if (hasMode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    std::string redir;
    const char *finalPath = ((flags & O_ACCMODE) == O_RDONLY)
                                ? maybe_redirect_dependencies(path, redir, true)
                                : path;
    fn_open_t fn = g_orig_unity_open ? g_orig_unity_open : ::open;
    return hasMode ? fn(finalPath, flags, mode) : fn(finalPath, flags);
}

static FILE *hook_unity_fopen(const char *path, const char *mode) {
    std::string redir;
    const char *finalPath = (mode && mode[0] == 'r')
                                ? maybe_redirect_dependencies(path, redir, true)
                                : path;
    fn_fopen_t fn = g_orig_unity_fopen ? g_orig_unity_fopen : ::fopen;
    return fn(finalPath, mode);
}

static int hook_unity_stat(const char *path, struct stat *st) {
    std::string redir;
    const char *finalPath = maybe_redirect_dependencies(path, redir, false);
    fn_stat_t fn = g_orig_unity_stat ? g_orig_unity_stat : ::stat;
    return fn(finalPath, st);
}

static int hook_unity_lstat(const char *path, struct stat *st) {
    std::string redir;
    const char *finalPath = maybe_redirect_dependencies(path, redir, false);
    fn_lstat_t fn = g_orig_unity_lstat ? g_orig_unity_lstat : ::lstat;
    return fn(finalPath, st);
}

static int hook_unity_access(const char *path, int mode) {
    std::string redir;
    const char *finalPath = maybe_redirect_dependencies(path, redir, false);
    fn_access_t fn = g_orig_unity_access ? g_orig_unity_access : ::access;
    return fn(finalPath, mode);
}

static bool all_patched(const GotHookEntry *entries, size_t count) {
    for (size_t i = 0; i < count; ++i) {
        if (!entries[i].patched) return false;
    }
    return true;
}

static void *hook_watcher_thread(void *) {
    LOGI("Watcher thread started, waiting for libunity.so & libil2cpp.so...");
    g_orig_dlsym = dlsym;

    GotHookEntry unityEntries[] = {
        {"open",   reinterpret_cast<void *>(&hook_unity_open),   reinterpret_cast<void **>(&g_orig_unity_open),   false},
        {"fopen",  reinterpret_cast<void *>(&hook_unity_fopen),  reinterpret_cast<void **>(&g_orig_unity_fopen),  false},
        {"stat",   reinterpret_cast<void *>(&hook_unity_stat),   reinterpret_cast<void **>(&g_orig_unity_stat),   false},
        {"lstat",  reinterpret_cast<void *>(&hook_unity_lstat),  reinterpret_cast<void **>(&g_orig_unity_lstat),  false},
        {"access", reinterpret_cast<void *>(&hook_unity_access), reinterpret_cast<void **>(&g_orig_unity_access), false},
    };
    GotHookEntry il2cppEntries[] = {
        {"dlsym",  reinterpret_cast<void *>(&my_dlsym),          reinterpret_cast<void **>(&g_orig_dlsym),        false},
    };

    BatchHookCtx unityCtx{"libunity.so", unityEntries, sizeof(unityEntries) / sizeof(unityEntries[0])};
    BatchHookCtx il2cppCtx{"libil2cpp.so", il2cppEntries, sizeof(il2cppEntries) / sizeof(il2cppEntries[0])};

    bool unityDone = false;
    bool il2cppDone = false;

    for (int attempt = 0; attempt < 600; ++attempt) {
        if (!unityDone) {
            dl_iterate_phdr(phdr_batch_callback, &unityCtx);
            if (all_patched(unityCtx.entries, unityCtx.count)) {
                unityDone = true;
                LOGI("Hooked ALL libunity.so manifest I/O (5/5) in single batch on attempt %d", attempt + 1);
            }
        }
        if (!il2cppDone) {
            dl_iterate_phdr(phdr_batch_callback, &il2cppCtx);
            if (all_patched(il2cppCtx.entries, il2cppCtx.count)) {
                il2cppDone = true;
                g_hook_installed.store(true);
                LOGI("Successfully hooked libil2cpp.so dlsym on attempt %d!", attempt + 1);
            }
        }
        if (unityDone && il2cppDone) {
            return nullptr;
        }
        usleep(20000);
    }
    if (!unityDone) LOGW("Timed out waiting for all libunity.so hooks!");
    if (!il2cppDone) LOGE("Timed out waiting for libil2cpp.so!");
    return nullptr;
}

static void start_hook_once() {
    static std::atomic<bool> started{false};
    bool expected = false;
    if (!started.compare_exchange_strong(expected, true)) return;

    pthread_t tid;
    if (pthread_create(&tid, nullptr, hook_watcher_thread, nullptr) == 0) {
        pthread_detach(tid);
    } else {
        LOGE("Failed to spawn watcher thread");
    }
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_jvm = vm;
    LOGI("libazurlane_fix.so JNI_OnLoad (native Lua C API v2)");
    start_hook_once();
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_com_unity3d_player_UnityPlayerActivity_alFixInit(JNIEnv *env, jclass /*clazz*/, jobject context) {
    LOGI("UnityPlayerActivity.init called!");
    if (context) {
        jclass ctxCls = env->GetObjectClass(context);

        jmethodID getAssetsMid = env->GetMethodID(ctxCls, "getAssets", "()Landroid/content/res/AssetManager;");
        if (getAssetsMid) {
            jobject amObj = env->CallObjectMethod(context, getAssetsMid);
            if (amObj) {
                std::lock_guard<std::mutex> lk(g_mutex);
                if (!g_asset_manager_global) {
                    g_asset_manager_global = env->NewGlobalRef(amObj);
                    g_asset_mgr = AAssetManager_fromJava(env, g_asset_manager_global);
                    LOGI("Cached AAssetManager=%p", g_asset_mgr);
                }
                env->DeleteLocalRef(amObj);
            }
        }

        jmethodID getExtMid = env->GetMethodID(ctxCls, "getExternalFilesDir", "(Ljava/lang/String;)Ljava/io/File;");
        if (getExtMid) {
            jobject fileObj = env->CallObjectMethod(context, getExtMid, nullptr);
            if (fileObj) {
                jclass fileCls = env->GetObjectClass(fileObj);
                jmethodID getPathMid = env->GetMethodID(fileCls, "getAbsolutePath", "()Ljava/lang/String;");
                if (getPathMid) {
                    auto jpath = static_cast<jstring>(env->CallObjectMethod(fileObj, getPathMid));
                    if (jpath) {
                        const char *cpath = env->GetStringUTFChars(jpath, nullptr);
                        if (cpath) {
                            g_external_files_dir = cpath;
                            LOGI("External files dir: %s", cpath);
                            env->ReleaseStringUTFChars(jpath, cpath);
                        }
                        env->DeleteLocalRef(jpath);
                    }
                }
                env->DeleteLocalRef(fileCls);
                env->DeleteLocalRef(fileObj);
            }
        }

        env->DeleteLocalRef(ctxCls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    start_hook_once();
}
