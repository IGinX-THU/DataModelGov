package com.tsinghua.dmgcpp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * C_runtime C工程定位/补齐(供 DmgCppModelingRunner 在无 Spring 依赖下兜底):
 * 配置层(cpp.program-root/matlab.r06.root)交付树不可用时,从 cfg 路径向上找项目
 * programs 根(含 m_program_adaptive_tune/AFO_V_2),缺 C_runtime 时从运行 jar
 * 解压补齐——与 TestbenchService.ensureCRuntime 同语义,保证建模类任务在零 MATLAB
 * 目标机上也能拿到含 Turboshaft-TS.mdl 的 C_runtime。
 */
public final class CRuntimeProvisioner {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(CRuntimeProvisioner.class);

    /** 交付树在 jar/classpath 内的 programs 基路径(与 TestbenchService.R06_IN_CLASSPATH 同源)。 */
    private static final String CLASSPATH_PROGRAMS_BASE = "matlab/delivery/programs";

    private static final String[] PROGRAM_DIR_MARKERS = {"m_program_adaptive_tune", "AFO_V_2"};

    private CRuntimeProvisioner() {
    }

    /** C_runtime C工程完整性判定(与 TestbenchService.hasCProjectFiles 同口径)。 */
    public static boolean hasCProjectFiles(File dir) {
        return dir != null && dir.isDirectory()
                && new File(dir, "Turboshaft-TS.mdl").isFile()
                && new File(dir, "Turboshaft-TS-Split.mdl").isFile()
                && (new File(dir, "x64/Release/GTESS.dll").isFile()
                    || new File(dir, "x64/Release/GTESS.so").isFile());
    }

    /** 从候选路径(通常为 cfg 内各文件/目录路径)向上定位 programs 根。 */
    public static File findProgramsRoot(Collection<String> paths) {
        if (paths == null) return null;
        for (String p : paths) {
            if (p == null || p.trim().isEmpty()) continue;
            File f = new File(p.trim());
            for (int i = 0; i < 10 && f != null; i++, f = f.getParentFile()) {
                if (!f.isDirectory()) continue;
                File hit = programsRootMarker(f);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** 目录本身是 programs 根(子目录含交付程序)返回自身;或其 programs 子层是根则返回之;否则 null。 */
    private static File programsRootMarker(File dir) {
        File[] subs = dir.listFiles(File::isDirectory);
        if (subs == null) return null;
        boolean selfRoot = false;
        File programsSub = null;
        for (File d : subs) {
            String n = d.getName();
            for (String marker : PROGRAM_DIR_MARKERS) {
                if (marker.equals(n)) selfRoot = true;
            }
            if ("programs".equals(n) && hasProgramMarker(d)) programsSub = d;
        }
        if (selfRoot) return dir;
        return programsSub;
    }

    private static boolean hasProgramMarker(File dir) {
        File[] subs = dir.listFiles(File::isDirectory);
        if (subs == null) return false;
        for (File d : subs) {
            for (String marker : PROGRAM_DIR_MARKERS) {
                if (marker.equals(d.getName())) return true;
            }
        }
        return false;
    }

    /**
     * 确保 programs 根下有完整 C_runtime:已有(或同级子目录已有)直接返回;
     * 缺失时从运行 jar/classpath 解压补齐。失败返回 null(调用方继续走原有报错链路)。
     */
    public static File ensureCRuntime(File programsRoot) {
        if (programsRoot == null || !programsRoot.isDirectory()) return null;
        File dest = new File(programsRoot, "C_runtime");
        if (hasCProjectFiles(dest)) return dest;
        File[] subs = programsRoot.listFiles(File::isDirectory);
        if (subs != null) {
            for (File d : subs) {
                if (hasCProjectFiles(d)) return d; // 程序树已有C工程(名字不叫C_runtime)
            }
        }
        Path jar = runningJar();
        if (jar == null) {
            log.warn("CRuntimeProvisioner: 未找到运行 jar,无法自动补齐 C_runtime: {}", programsRoot);
            return null;
        }
        try {
            Files.createDirectories(dest.toPath());
            String[] prefixes = {
                    "BOOT-INF/classes/" + CLASSPATH_PROGRAMS_BASE + "/C_runtime/",
                    CLASSPATH_PROGRAMS_BASE + "/C_runtime/"
            };
            int n = 0;
            try (ZipFile zf = new ZipFile(jar.toFile())) {
                java.util.Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    String rel = null;
                    for (String prefix : prefixes) {
                        if (e.getName().startsWith(prefix)) {
                            rel = e.getName().substring(prefix.length());
                            break;
                        }
                    }
                    if (rel == null || rel.isEmpty()) continue;
                    File out = new File(dest, rel);
                    Files.createDirectories(out.getParentFile().toPath());
                    Files.copy(zf.getInputStream(e), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    n++;
                }
            }
            if (!hasCProjectFiles(dest)) {
                log.warn("CRuntimeProvisioner: jar 内 C_runtime 不完整(解压 {} 个文件): {}", n, dest);
                return null;
            }
            log.info("CRuntimeProvisioner: 已从 jar 补齐项目程序树 C_runtime: {} -> {}", jar, dest);
            return dest;
        } catch (IOException e) {
            log.warn("CRuntimeProvisioner: C_runtime 解压失败: {}", e.getMessage());
            return null;
        }
    }

    /** 定位运行 jar(datamodelgov-server*.jar,工作目录向下3层,与 TestbenchService.classpathProgramJar 同口径)。 */
    private static Path runningJar() {
        try (Stream<Path> roots = Files.walk(new File("").getAbsoluteFile().toPath(), 3)) {
            return roots.filter(pp -> pp.getFileName() != null
                            && pp.getFileName().toString().endsWith(".jar")
                            && pp.getFileName().toString().startsWith("datamodelgov-server"))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }
}
