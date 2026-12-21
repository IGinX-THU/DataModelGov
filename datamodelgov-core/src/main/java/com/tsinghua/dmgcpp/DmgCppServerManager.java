package com.tsinghua.dmgcpp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/** dmg-server 进程托管：随 Java 服务启停，健康检查通过后才标记可用。 */
@Component
public class DmgCppServerManager {

    private static final Logger log = LoggerFactory.getLogger(DmgCppServerManager.class);

    /** 当前运行平台：bin/linux 与 bin/windows 双平台布局下按 OS 自动选择引擎产物。 */
    private static final boolean ON_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    @Autowired
    private DmgCppProperties properties;

    @Autowired
    private DmgCppClient client;

    @Autowired(required = false)
    private com.tsinghua.engine.DeliveryTreeLocator deliveryTree;

    private volatile boolean available;
    private volatile Process process;
    private Path home;

    @PostConstruct
    public void init() {
        if (!properties.isEnabled()) {
            log.info("dmg-cpp 引擎未启用(engine.mode={})", properties.getEngineMode());
            return;
        }
        if (client.health()) {
            available = true;
            log.info("dmg-cpp 引擎已就绪(外部 dmg-server): {}", properties.getBaseUrl());
            warmUpAsync();
            return;
        }
        home = resolveHome();
        if (home == null) {
            log.warn("dmg-cpp 已启用但未找到 DataModelGov-cpp 目录；保持 MATLAB/Octave 回退路径");
            return;
        }
        Path bin = binDir();
        if (bin == null) {
            log.warn("dmg-cpp 已启用但 {} 下没有当前平台({})的引擎产物；保持回退路径",
                    home, ON_WINDOWS ? "windows" : "linux");
            return;
        }
        Path server = pickExecutable(bin);
        if (server == null) {
            log.warn("dmg-cpp 已启用但 {} 下没有 dmg-server 可执行文件；保持回退路径", home.resolve("bin"));
            return;
        }

        try {
            URL u = new URL(properties.getBaseUrl());
            String host = u.getHost() == null || u.getHost().isEmpty() ? "127.0.0.1" : u.getHost();
            int port = u.getPort() > 0 ? u.getPort() : 18080;
            Path worker = bin.resolve(exeName("dmg-worker"));

            // 端口上已有健康实例(上次 Java 异常退出残留/手工启动):直接复用,不再拉起新进程
            if (client.health()) {
                available = true;
                process = null;
                log.info("dmg-cpp 引擎已就绪(复用运行中的 dmg-server): {}", properties.getBaseUrl());
                warmUpAsync();
                return;
            }

            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(server.toString());
            cmd.add("--host"); cmd.add(host);
            cmd.add("--port"); cmd.add(String.valueOf(port));
            if (Files.isRegularFile(worker)) {
                cmd.add("--worker"); cmd.add(worker.toString());
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(home.toFile());
            Path logDir = home.resolve("logs");
            Files.createDirectories(logDir);
            pb.redirectErrorStream(true);
            pb.redirectOutput(logDir.resolve("dmg-server.log").toFile());
            process = pb.start();
            log.info("dmg-server 已拉起: url={}", properties.getBaseUrl());

            long deadline = System.currentTimeMillis() + properties.getStartTimeoutSec() * 1000L;
            while (System.currentTimeMillis() < deadline) {
                if (client.health()) {
                    available = true;
                    log.info("dmg-cpp 引擎就绪: {}", properties.getBaseUrl());
                    warmUpAsync();
                    return;
                }
                if (!process.isAlive()) {
                    // 拉起即退出常见于端口被占:再探测一次,健康则复用已有实例
                    if (client.health()) {
                        available = true;
                        process = null;
                        log.info("dmg-server 本实例退出但端口上已有健康实例,复用: {}", properties.getBaseUrl());
                        warmUpAsync();
                        return;
                    }
                    log.warn("dmg-server 启动后退出了，详见 {}", logDir.resolve("dmg-server.log"));
                    process = null;
                    return;
                }
                try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            log.warn("dmg-server 启动超时({}s)，保持回退路径", properties.getStartTimeoutSec());
        } catch (Exception e) {
            log.warn("dmg-server 启动失败: {}", e.getMessage(), e);
            process = null;
        }
    }

    public boolean isAvailable() {
        if (!properties.isEnabled() || !available) return false;
        Process p = process;
        if (p != null && !p.isAlive()) {
            available = false;
            process = null;
            return false;
        }
        return true;
    }

    /**
     * C++ 引擎预热（与 MATLAB 引擎池预热的语义对齐）：
     * 就绪后异步走一次 dmg-server -> dmg-worker 完整链路(/v1/catalog)，
     * 验证 worker 可执行并预热二进制/库的系统页缓存，首个任务不再承担首次调用的探测成本。
     * 失败只告警不阻断就绪状态，首个任务时自然重试。
     */
    private void warmUpAsync() {
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                client.catalog();
                log.info("dmg-cpp 引擎预热完成(worker 链路验证通过)");
            } catch (Exception e) {
                log.warn("dmg-cpp 引擎预热失败(不影响就绪状态): {}", e.getMessage());
            }
        });
    }

    /** 当前平台的 bin 目录：bin/linux|bin/windows 双平台布局优先，回退扁平 bin/，再回退开发态 build/bin 的上级。 */
    private Path binDir() {
        if (home == null) return null;
        Path plat = home.resolve("bin").resolve(ON_WINDOWS ? "windows" : "linux");
        if (Files.isDirectory(plat)) return plat;
        Path flat = home.resolve("bin");
        return Files.isDirectory(flat) ? flat : null;
    }

    /** 平台可执行文件名：Windows 补 .exe，Linux 用原名。 */
    private static String exeName(String base) {
        return ON_WINDOWS ? base + ".exe" : base;
    }

    public String gtessMainLibrary() {
        return resolveGtessLibrary("gtess_main");
    }

    public String gtessAfoLibrary() {
        return resolveGtessLibrary("gtess_afo");
    }

    /** gtess 库解析：显式配置优先；否则按平台找 libgtess_xxx.so / gtess_xxx.dll(兼容 lib 前缀)，部署树缺文件回退开发态 build 产物。 */
    private String resolveGtessLibrary(String name) {
        String configured = "gtess_main".equals(name)
                ? properties.getGtessMainLibrary() : properties.getGtessAfoLibrary();
        if (!configured.isEmpty()) return configured;
        if (home == null) return "";
        String[] candidates = ON_WINDOWS
                ? new String[]{name + ".dll", "lib" + name + ".dll"}
                : new String[]{"lib" + name + ".so"};
        Path bin = binDir();
        if (bin != null) {
            for (String c : candidates) {
                Path p = bin.resolve(c);
                if (Files.isRegularFile(p)) return p.toString();
            }
        }
        for (String c : candidates) {
            Path p = home.resolve("build/bin").resolve(c);
            if (Files.isRegularFile(p)) return p.toString();
        }
        // 未找到时返回平台约定名，便于日志/下游明确期望
        Path bin2 = bin != null ? bin : home.resolve("bin");
        return bin2.resolve(candidates[0]).toString();
    }

    /**
     * C++ 引擎程序层目录(含 m_program_adaptive_tune / AFO_V_2 / C_runtime 等):
     * 1) cpp.program-root 配置优先——相对路径按工作目录解析;配置到交付树根/程序层/程序目录
     *    均可,自动向下最多3层定位含 m_program_adaptive_tune 的 programs 层(与 matlab.r06.root 同语义);
     * 2) 回退 matlab.r06.root 配置的交付树 programs 层(MATLAB 同源配置,一份配置两引擎共用);
     * 3) 均未配置返回 null,调用方按项目自包含副本(<workdir>/programs)兜底。
     */
    public File programsDir() {
        String cfg = properties.getProgramRoot();
        if (!cfg.isEmpty()) {
            File f = new File(cfg);
            if (!f.isAbsolute()) f = new File(".", cfg);
            f = f.getAbsoluteFile();
            if (f.isDirectory()) {
                File hit = locatePrograms(f, 3);
                if (hit != null) return hit;
            }
            log.warn("cpp.program-root 未定位到含 m_program_adaptive_tune 的程序层,回退交付树配置: {}", cfg);
        }
        if (deliveryTree != null) {
            try {
                File p = deliveryTree.programsDir();
                if (p != null && p.isDirectory()) return p;
            } catch (Exception e) {
                log.debug("交付树 programs 层解析失败: {}", e.getMessage());
            }
        }
        return null;
    }

    /** programs 层下具体程序目录(如 m_program_adaptive_tune / AFO_V_2);不存在返回 null。 */
    public File programDir(String sub) {
        File p = programsDir();
        if (p == null) return null;
        File d = new File(p, sub);
        return d.isDirectory() ? d : null;
    }

    /** 程序层定位:目录本身/其 programs 子层/向下最多 depth 层,认准含 m_program_adaptive_tune 的目录。 */
    private static File locatePrograms(File dir, int depth) {
        if (new File(dir, "m_program_adaptive_tune").isDirectory()) return dir;
        File sub = new File(dir, "programs");
        if (new File(sub, "m_program_adaptive_tune").isDirectory()) return sub;
        if (depth <= 0) return null;
        File[] list = dir.listFiles(File::isDirectory);
        if (list == null) return null;
        for (File c : list) {
            File hit = locatePrograms(c, depth - 1);
            if (hit != null) return hit;
        }
        return null;
    }

    @PreDestroy
    public void destroy() {
        Process p = process;
        if (p == null || !p.isAlive()) return;
        log.info("停止 dmg-server");
        p.destroy();
        try {
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private Path resolveHome() {
        String configured = properties.getHome();
        java.util.List<Path> candidates = new java.util.ArrayList<>();
        if (!configured.isEmpty()) candidates.add(Paths.get(configured));
        candidates.add(Paths.get("DataModelGov-cpp"));
        candidates.add(Paths.get("..", "DataModelGov-cpp"));
        candidates.add(Paths.get(System.getProperty("user.dir", "."), "DataModelGov-cpp"));
        for (Path c : candidates) {
            Path abs = c.toAbsolutePath().normalize();
            if (Files.isDirectory(abs.resolve("bin")) || Files.isDirectory(abs.resolve("src"))) return abs;
        }
        return null;
    }

    /** 当前平台 bin 下定位 dmg-server(.exe)：直接命中优先；麒麟 zip 丢执行位等场景按前缀兜底扫描。 */
    private Path pickExecutable(Path bin) {
        if (!Files.isDirectory(bin)) return null;
        Path direct = bin.resolve(exeName("dmg-server"));
        if (Files.isRegularFile(direct)) return direct;
        try (java.util.stream.Stream<Path> s = Files.list(bin)) {
            return s.filter(p -> p.getFileName().toString().startsWith("dmg-server"))
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }
}
