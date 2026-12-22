package com.tsinghua.dmgcpp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tsinghua.matlab.MatlabFunctionRunner;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 建模类任务走 dmg-cpp worker 的执行句柄。
 *
 * <p>不改动 Controller 与前端文件契约：Java 侧仍写 adapter/config.json 与 result.json，
 * 本类把 config 翻译成 C++ 任务契约，提交 /v1/tasks，等待结束后把
 * adapter/task-result.json 拷回 Java 侧约定的 resultFile。</p>
 */
public final class DmgCppModelingRunner implements ModelingTaskRunner {

    private final DmgCppClient client;
    private final DmgCppServerManager manager;
    private final DmgCppProperties properties;
    private final File adapterDir;
    private final String function;
    private final File configFile;
    private final File logFile;
    private final MatlabFunctionRunner.ProgressCancellationSink sink;
    private final Map<String, Object> config;
    private final String featureId;
    private final String action;

    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private volatile String jobId;

    public DmgCppModelingRunner(DmgCppClient client, DmgCppServerManager manager,
                                DmgCppProperties properties, File adapterDir, String function,
                                File configFile, File logFile,
                                MatlabFunctionRunner.ProgressCancellationSink sink) throws IOException {
        this.client = client;
        this.manager = manager;
        this.properties = properties;
        this.adapterDir = adapterDir;
        this.function = function;
        this.configFile = configFile;
        this.logFile = logFile;
        this.sink = sink;
        this.config = new ObjectMapper().readValue(configFile, new TypeReference<Map<String, Object>>() { });
        String[] fa = resolveFeature(function, config);
        this.featureId = fa[0];
        this.action = fa[1];
    }

    @Override
    public Object run() throws Exception {
        Map<String, Object> cppConfig = translate(config);
        progress("dmg-cpp 提交建模任务: feature=" + featureId + ", action=" + action);
        Map<String, Object> submitted = client.submitTask(featureId, action,
                adapterDir.getAbsolutePath(), cppConfig);
        jobId = str(submitted.get("jobId"));
        if (jobId == null || jobId.isEmpty()) {
            throw new IOException("dmg-cpp 未返回 jobId: " + submitted);
        }
        if (cancelRequested.get()) {
            client.taskStop(jobId);
        }

        Map<String, Object> status = client.waitTask(jobId, properties.getTaskTimeoutMs());
        String st = str(status.get("status"));
        copyArtifacts();
        if (cancelRequested.get() || "STOPPED".equalsIgnoreCase(st)
                || "CANCELLED".equalsIgnoreCase(st)) {
            progress("dmg-cpp 任务已停止: " + jobId);
            return "ok";
        }
        if ("FAILED".equalsIgnoreCase(st)) {
            // C++ worker 把异常原因写进 task-result.json 的 error 字段；只报 exitCode=1 无法定位
            String detail = cppTaskError();
            throw new IOException("dmg-cpp 建模任务失败: feature=" + featureId
                    + ", job=" + jobId + ", exitCode=" + status.get("exitCode")
                    + (detail == null || detail.isEmpty() ? "" : "; C++错误: " + detail));
        }
        progress("dmg-cpp 建模任务完成: " + jobId);
        // 适配器原始返回值在此路径无意义，结果统一从 resultFile 回读（与 MATLAB 路径一致）。
        return "ok";
    }

    @Override
    public void requestCancel() {
        cancelRequested.set(true);
        String id = jobId;
        if (id != null && !id.isEmpty()) {
            try {
                client.taskStop(id);
                progress("dmg-cpp 已请求停止任务: " + id);
            } catch (Exception e) {
                progress("dmg-cpp 停止请求失败: " + e.getMessage());
            }
        }
    }

    private Map<String, Object> translate(Map<String, Object> src) {
        Map<String, Object> out = new LinkedHashMap<>(src);
        // Java 适配器把业务参数放在 request/configuration/config 中，C++ 服务读取顶层字段。
        for (String key : new String[]{"request", "configuration", "config"}) {
            Object nested = src.get(key);
            if (nested instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) nested).entrySet()) {
                    if (e.getKey() instanceof String && !out.containsKey(e.getKey())) {
                        out.put((String) e.getKey(), e.getValue());
                    }
                }
            }
        }
        // TC27 UQ 等适配器把业务参数包在 request.options 里，C++ 任务函数只认顶层字段。
        // 只展开一层 options（不递归 uqConfig 等嵌套对象），避免覆盖显式给出的顶层配置。
        Object nestedOptions = out.get("options");
        if (nestedOptions instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) nestedOptions).entrySet()) {
                if (e.getKey() instanceof String && !out.containsKey(e.getKey())) {
                    out.put((String) e.getKey(), e.getValue());
                }
            }
        }
        // F3 自演化 UQ 适配器(dmg_evolution_task)把业务参数包在 uqConfig 里——MATLAB 侧读
        // c.uqConfig,C++ 侧只认顶层字段;不展开会导致 outputRoot/sourceWorkbook/method 全部
        // 丢失,C++ f3_uq 把交付 Excel 写到 worker 工作目录而非 evolution-uq-<runId>/,
        // UQ 记录标记 COMPLETED 却永远找不到交付(明细读取报"未找到UQ交付Excel")。
        Object uqCfg = out.get("uqConfig");
        if (uqCfg instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) uqCfg).entrySet()) {
                if (e.getKey() instanceof String && !out.containsKey(e.getKey())) {
                    out.put((String) e.getKey(), e.getValue());
                }
            }
        }
        Object root = out.get("root");
        if (root instanceof Map) {
            String workbook = firstString(((Map<?, ?>) root).get("workbook"));
            if (workbook != null && !workbook.isEmpty() && firstString(out.get("rootModelFile")) == null) {
                out.put("rootModelFile", workbook);
            }
        }
        Object sorties = out.get("sorties");
        if (sorties instanceof Collection) {
            for (Object item : (Collection<?>) sorties) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> sortie = (Map<String, Object>) item;
                alias(sortie, "identificationFile", "identificationFile", "measurementFile", "trainingFile");
                alias(sortie, "trainingFile", "trainingFile", "measurementFile", "identificationFile");
                String parent = firstString(sortie.get("parentWorkbook"));
                if (parent == null || parent.isEmpty()) {
                    String rootModel = firstString(out.get("rootModelFile"));
                    if (rootModel != null) sortie.put("parentWorkbook", rootModel);
                }
            }
        }
        alias(out, "trainingFile", "trainingFile", "identificationFile");
        alias(out, "trainingHistoryFile", "trainingHistoryFile", "historyFile");
        alias(out, "outputRoot", "outputRoot", "outputDirectory", "outputDir", "resultDirectory");
        alias(out, "point_id", "point_id", "_cid");

        String runtime = firstString(out.get("runtimeDirectory"), out.get("programRoot"), out.get("sourceDirectory"));
        if (runtime == null || runtime.isEmpty()) {
            // GTESS 从 C_runtime C工程加载 Turboshaft-TS.mdl/MAP(与 MATLAB resolve_c_root 同源):
            // 配置层 cpp.program-root/matlab.r06.root 的 C_runtime 优先,再按配置文件路径向上扫描
            File pd = manager.programDir("C_runtime");
            if (pd != null && new File(pd, "Turboshaft-TS.mdl").isFile()) {
                runtime = pd.getAbsolutePath();
            } else {
                try {
                    runtime = inferRuntimeDir(out);
                } catch (IllegalStateException notFound) {
                    // 目标机零 MATLAB 且未配置交付树:C_runtime 只在 jar 内,项目程序树还没解压过。
                    // 从 cfg 路径向上找 programs 根并从 jar 补齐 C_runtime(CRuntimeProvisioner 兜底)。
                    List<String> cfgPaths = new ArrayList<>();
                    collectPaths(out, cfgPaths, 0);
                    File cr = CRuntimeProvisioner.ensureCRuntime(CRuntimeProvisioner.findProgramsRoot(cfgPaths));
                    if (cr == null) throw notFound;
                    progress("dmg-cpp runtimeDirectory 由 jar 补齐项目程序树 C_runtime: " + cr);
                    runtime = cr.getAbsolutePath();
                }
            }
        }
        if (runtime != null && !runtime.isEmpty()) out.put("runtimeDirectory", normalize(runtime));
        String lib = manager.gtessMainLibrary();
        if (lib != null && !lib.isEmpty()) out.put("gtessLibraryPath", normalize(lib));
        return out;
    }

    private static void alias(Map<String, Object> out, String target, String... sources) {
        if (firstString(out.get(target)) != null && !firstString(out.get(target)).isEmpty()) return;
        for (String s : sources) {
            String v = firstString(out.get(s));
            if (v != null && !v.isEmpty()) {
                out.put(target, v);
                return;
            }
        }
    }

    private static String firstString(Object... values) {
        for (Object v : values) {
            if (v instanceof String && !((String) v).trim().isEmpty()) return ((String) v).trim();
        }
        return null;
    }

    private String inferRuntimeDir(Map<String, Object> cfg) {
        List<String> paths = new ArrayList<>();
        collectPaths(cfg, paths, 0);
        for (String p : paths) {
            File f = new File(p);
            for (int i = 0; i < 10 && f != null; i++) {
                // 该目录自身或其 C_runtime 子目录含模型即命中(C_runtime 特征,resolve_c_root 同源)
                File hit = locateCProject(f);
                if (hit != null) return hit.getAbsolutePath();
                f = f.getParentFile();
            }
        }
        for (String candidate : new String[]{"program/C_runtime", "programs/C_runtime",
                "../program/C_runtime", "C_runtime"}) {
            File f = new File(candidate).getAbsoluteFile();
            if (new File(f, "Turboshaft-TS.mdl").isFile()) return f.getAbsolutePath();
        }
        throw new IllegalStateException("dmg-cpp 无法确定 runtimeDirectory(未找到含 Turboshaft-TS.mdl 的"
                + " C_runtime C工程);请配置 cpp.program-root 指向交付程序层,或在配置中显式给出 runtimeDirectory");
    }

    /** 定位目录下含 Turboshaft-TS.mdl 的 C 工程:优先 <dir>/C_runtime,再按子目录特征扫描。 */
    private static File locateCProject(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File sub = new File(dir, "C_runtime");
        if (sub.isDirectory() && new File(sub, "Turboshaft-TS.mdl").isFile()) return sub;
        if (new File(dir, "Turboshaft-TS.mdl").isFile()) return dir;
        File[] subs = dir.listFiles(File::isDirectory);
        if (subs != null) {
            for (File d : subs) {
                if (new File(d, "Turboshaft-TS.mdl").isFile()) return d;
            }
        }
        return null;
    }

    private static void collectPaths(Object value, List<String> out, int depth) {
        if (value == null || depth > 6) return;
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.contains("/") || s.contains("\\")) out.add(s);
        } else if (value instanceof Map) {
            for (Object v : ((Map<?, ?>) value).values()) collectPaths(v, out, depth + 1);
        } else if (value instanceof Collection) {
            for (Object v : (Collection<?>) value) collectPaths(v, out, depth + 1);
        }
    }

    private static String[] resolveFeature(String function, Map<String, Object> cfg) throws IOException {
        String action = str(cfg.get("action"));
        if ("dmg_tc24_task".equals(function)) {
            String task = str(cfg.get("task"));
            if ("uq".equals(task)) return new String[]{"F-07-TC24", "run"};
            if ("preview".equals(task)) return new String[]{"F-01", "preview"};
            return new String[]{"F-01", "identify"};
        }
        if ("dmg_tc24_predict".equals(function)) return new String[]{"F-08-TC24", "predict"};
        if ("dmg_tc27_task".equals(function)) {
            return new String[]{"F-02", "prepare".equals(action) ? "preview" : "run"};
        }
        if ("dmg_tc27_transient_task".equals(function)) {
            return new String[]{"F-03", "prepare".equals(action) ? "preview" : "run"};
        }
        if ("dmg_tc27_uq_task".equals(function)) return new String[]{"F-07-TC27", "run"};
        if ("dmg_evolution_task".equals(function)) return new String[]{"F-06", normalizeAction(action)};
        if ("dmg_f3_task".equals(function)) {
            Object n = cfg.get("config");
            Map<?, ?> node = n instanceof Map ? (Map<?, ?>) n : null;
            if (node != null && node.containsKey("sorties")) {
                return new String[]{"F-06", normalizeAction(action)};
            }
            if ("uqrun".equals(action) || "uqassessment".equals(action)) {
                return new String[]{"F-07-F3", action};
            }
            boolean transientTask = node != null && node.containsKey("runId");
            return new String[]{transientTask ? "F-05" : "F-04", normalizeAction(action)};
        }
        throw new IOException("dmg-cpp 暂不支持该建模入口，保留 MATLAB 路径: " + function);
    }

    private static String normalizeAction(String action) {
        if (action == null || action.isEmpty()) return "run";
        if ("execute".equals(action)) return "run";
        return action;
    }

    private void copyArtifacts() throws IOException {
        File cppAdapter = new File(adapterDir, "adapter");
        File cppResult = new File(cppAdapter, "task-result.json");
        String target = str(config.get("resultFile"));
        if (cppResult.isFile()) {
            File targetFile = target == null || target.isEmpty()
                    ? new File(adapterDir, "task-result.json") : new File(target);
            File parent = targetFile.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.copy(cppResult.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        File cppLog = new File(cppAdapter, "task-run.log");
        if (cppLog.isFile() && logFile != null) {
            File parent = logFile.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.copy(cppLog.toPath(), logFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            List<String> lines = Files.readAllLines(cppLog.toPath(), StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.max(0, lines.size() - 20), lines.size())) {
                progress(line);
            }
        }
    }

    /** 读取 C++ worker 写入 task-result.json 的 error 字段，避免失败信息只剩 exitCode。 */
    private String cppTaskError() {
        File[] candidates = new File[]{
                new File(adapterDir, "adapter/task-result.json"),
                new File(adapterDir, "task-result.json")};
        for (File f : candidates) {
            if (!f.isFile()) continue;
            try {
                Map<String, Object> body = new ObjectMapper()
                        .readValue(f, new TypeReference<Map<String, Object>>() { });
                String err = str(body.get("error"));
                if (err != null && !err.isEmpty()) return err;
            } catch (Exception ignore) {
                // 结果文件可能尚未写完或不是 JSON，继续找下一个候选
            }
        }
        return null;
    }

    private void progress(String message) {
        if (sink != null && message != null && !message.trim().isEmpty()) sink.onProgress(message);
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String normalize(String p) {
        return p == null ? "" : p.replace('\\', '/');
    }
}
