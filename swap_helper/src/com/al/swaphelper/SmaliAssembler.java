package com.al.swaphelper;

import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder;
import com.android.tools.smali.dexlib2.writer.io.FileDataStore;
import com.android.tools.smali.smali.smaliFlexLexer;
import com.android.tools.smali.smali.smaliParser;
import com.android.tools.smali.smali.smaliTreeWalker;

import org.antlr.runtime.CommonTokenStream;
import org.antlr.runtime.tree.CommonTree;
import org.antlr.runtime.tree.CommonTreeNodeStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extracts JMBQ payload (MOD_MENU_*.zip or AL_Mod_Maker_*.apk) verbatim:
 *   - If zip contains assets/dex -> uses it directly as classes4.dex
 *   - If zip contains smali_classes4/*.smali -> assembles verbatim via standard smali engine
 *   - Always extracts assets/arch/{arm64_v8a, x86, x86_64}
 */
public final class SmaliAssembler {
    public interface Logger {
        void log(String msg);
    }

    public static final class JmbqPayload {
        public final File classes4Dex;
        public final File archDir;
        public JmbqPayload(File classes4Dex, File archDir) {
            this.classes4Dex = classes4Dex;
            this.archDir = archDir;
        }
    }

    private SmaliAssembler() {}

    public static JmbqPayload prepareFromArchive(File archiveFile, File workDir, Logger logger) throws Exception {
        IoUtils.deleteRecursive(workDir);
        workDir.mkdirs();
        File smaliDir = new File(workDir, "smali");
        File archDir = new File(workDir, "arch");
        archDir.mkdirs();
        File outDex = new File(workDir, "classes4.dex");

        boolean foundPrebuiltDex = false;
        int smaliCount = 0;
        int archCount = 0;
        byte[] buf = new byte[128 * 1024];

        try (ZipFile zf = new ZipFile(archiveFile)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.equals("assets/dex")) {
                    try (InputStream in = zf.getInputStream(e);
                         OutputStream out = new FileOutputStream(outDex)) {
                        IoUtils.copyStream(in, out, buf);
                    }
                    foundPrebuiltDex = true;
                } else if (name.startsWith("assets/arch/")) {
                    String leaf = name.substring("assets/arch/".length());
                    if (!leaf.isEmpty() && !leaf.contains("/") && !leaf.contains("..")) {
                        File dst = new File(archDir, leaf);
                        try (InputStream in = zf.getInputStream(e);
                             OutputStream out = new FileOutputStream(dst)) {
                            IoUtils.copyStream(in, out, buf);
                        }
                        archCount++;
                    }
                } else if (name.endsWith(".smali") && (name.startsWith("smali_classes4/") || name.startsWith("smali/"))) {
                    String rel = name.substring(name.indexOf('/') + 1);
                    if (rel.contains("..")) continue;
                    File dst = new File(smaliDir, rel);
                    File p = dst.getParentFile();
                    if (p != null && !p.exists()) p.mkdirs();
                    try (InputStream in = zf.getInputStream(e);
                         OutputStream out = new FileOutputStream(dst)) {
                        IoUtils.copyStream(in, out, buf);
                    }
                    smaliCount++;
                }
            }
        }

        if (archCount == 0) {
            throw new IllegalStateException("所选 JMBQ 包中未找到 assets/arch/* 原生库文件");
        }

        if (foundPrebuiltDex) {
            if (logger != null) logger.log("检测到预编译 JMBQ DEX（assets/dex），已直接提取，含 " + archCount + " 个架构库。");
            return new JmbqPayload(outDex, archDir);
        }

        if (smaliCount == 0) {
            throw new IllegalStateException("所选 JMBQ 包中既无 assets/dex 也无 smali_classes4/*.smali");
        }

        if (logger != null) logger.log("正在原样汇编 JMBQ smali（" + smaliCount + " 个文件）→ classes4.dex ...");
        assembleDirectory(smaliDir, outDex, 29);
        if (logger != null) logger.log("JMBQ classes4.dex 汇编完成（" + IoUtils.formatBytes(outDex.length()) + "），含 " + archCount + " 个架构库。");
        return new JmbqPayload(outDex, archDir);
    }

    private static void assembleDirectory(File smaliRoot, File outDex, int apiLevel) throws Exception {
        List<File> files = new ArrayList<>();
        collectSmaliFiles(smaliRoot, files);
        Collections.sort(files, Comparator.comparing(File::getAbsolutePath));

        int effectiveApi = Math.min(apiLevel, 29);
        Opcodes opcodes = new Opcodes(effectiveApi);
        DexBuilder dexBuilder = new DexBuilder(opcodes);

        for (File sf : files) {
            try (InputStreamReader reader = new InputStreamReader(new FileInputStream(sf), StandardCharsets.UTF_8)) {
                smaliFlexLexer lexer = new smaliFlexLexer(reader, effectiveApi);
                lexer.sourceFile = sf;
                CommonTokenStream tokens = new CommonTokenStream(lexer);
                smaliParser parser = new smaliParser(tokens);
                Object result = parser.smali_file();
                if (parser.state.syntaxErrors > 0 || lexer.lexerErrors > 0) {
                    throw new IllegalStateException("Smali 语法解析失败：" + sf.getName());
                }
                CommonTree tree = (CommonTree) result.getClass().getField("tree").get(result);
                CommonTreeNodeStream treeStream = new CommonTreeNodeStream(tree);
                treeStream.tokens = tokens;
                smaliTreeWalker walker = new smaliTreeWalker(treeStream);
                walker.opcodes = new Opcodes(effectiveApi);
                walker.dexBuilder = dexBuilder;
                walker.smali_file();
                if (walker.state.syntaxErrors > 0) {
                    throw new IllegalStateException("Smali 树遍历失败：" + sf.getName());
                }
            }
        }

        dexBuilder.writeTo(new FileDataStore(outDex));
    }

    private static void collectSmaliFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) collectSmaliFiles(f, out);
            else if (f.getName().endsWith(".smali")) out.add(f);
        }
    }
}
