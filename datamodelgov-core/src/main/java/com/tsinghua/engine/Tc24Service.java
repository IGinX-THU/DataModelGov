package com.tsinghua.engine;

import com.tsinghua.dmgcpp.DmgCppServerManager;
import com.tsinghua.dmgcpp.ModelingRunnerFactory;
import com.tsinghua.dmgcpp.ModelingTaskRunner;
import com.tsinghua.matlab.MatlabEnginePool;
import com.tsinghua.util.MojibakeUtil;
import com.tsinghua.util.UqDiagnostics;
import com.tsinghua.util.UqPointLocator;
import com.tsinghua.matlab.MatlabFunctionRunner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.tsinghua.engine.EngineModels.ModelingTask;
import com.tsinghua.engine.EngineModels.UqRecord;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 首链接入层:稳态试车建模(TC24,F-01)。
 * 按《程序调用与独立使用手册》第6章合同调用 R06 正式入口:
 *   result = Start_TC24_00_Offline(cfg), cfg = struct('task','identify','route',route,'options',o)
 * 程序在受控 MATLAB 工作进程中执行(MatlabFunctionRunner:引擎池 + 可取消 + 日志)。
 * 交付树只读:首次使用时把 m_program_adaptive_tune 复制为可写工作副本,再在其副本上加路径。
 */
@Slf4j
@Service
public class Tc24Service {

    /** R06 交付树根:支持绝对/相对文件路径;留空时自动探测工作区 resources 目录或从 classpath 解压。 */
    @Value("${matlab.engine.home:}")
    private String matlabHome;

    @Value("${matlab.engine.pool-size:4}")
    private int poolSize;

    @Value("${engine.mode:cpp}")
    private String engineMode;

    private final EngineProjectStore store;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Map<String, ModelingTaskRunner> running = new ConcurrentHashMap<>();
    /** 每任务运行代数:受理停止即落终态后允许立刻重新发起,旧执行按代数识别自己已过期,不再写回状态 */
    private final Map<String, java.util.concurrent.atomic.AtomicLong> runGens = new ConcurrentHashMap<>();
    private final Map<String, List<String>> logBuffers = new ConcurrentHashMap<>();
    private final Map<String, SseEmitter> uqLogEmitters = new ConcurrentHashMap<>();
    private final Map<String, Boolean> uqCancelPending = new ConcurrentHashMap<>();
    private volatile MatlabEnginePool enginePool;

    public Tc24Service(EngineProjectStore store) {
        this.store = store;
    }

    @PostConstruct
    void init() {
        // C++ 引擎已就绪时跳过 MATLAB 引擎池预热，目标机零 MATLAB 也能启动建模服务。
        if (dmgCppServer != null && dmgCppServer.isAvailable()) {
            log.info("TC24 接入层使用 DataModelGov-cpp 引擎，跳过 MATLAB 引擎池预热");
            return;
        }
        if ("matlab".equalsIgnoreCase(engineMode)) {
            enginePool = new MatlabEnginePool(poolSize, matlabHome);
            // 预热:启动常驻引擎(旧版程序预热已移除,新版辨识/UQ首次执行不再现启MATLAB)
            enginePool.init();
            log.info("TC24 接入层 MATLAB 引擎池已创建并预热(常驻1引擎): poolSize={}", poolSize);
        } else {
            log.info("engine.mode={}，MATLAB 引擎池不预热(C++ 引擎为默认后端)", engineMode);
        }
    }

    /** 新版接入层引擎池(引擎被禁用时为 null),供工作台状态聚合读取空闲/已建/上限/排队。 */
    public MatlabEnginePool enginePoolRef() {
        return enginePool;
    }

    private static final String R06_IN_CLASSPATH = "matlab/delivery/programs";

    /** 交付树根可配置解析(engine.r06.root):磁盘路径优先,classpath/内置资源/jar 兜底。 */
    @Autowired(required = false)
    private DeliveryTreeLocator deliveryTree;

    @Autowired
    private ModelingRunnerFactory modelingRunnerFactory;

    @Autowired(required = false)
    private DmgCppServerManager dmgCppServer;

    /** 交付树 programs 层 classpath 基准(配置 classpath 模式时跟随配置)。 */
    private String r06ProgramsBase() {
        return deliveryTree != null ? deliveryTree.classpathProgramsBase() : R06_IN_CLASSPATH;
    }

    /** 配置的磁盘交付树 programs 层;未配置或无效返回 null。 */
    private File deliveryProgramsDir() {
        return deliveryTree != null ? deliveryTree.programsDir() : null;
    }

    /** 程序包相对目录(工作副本根下保持交付树 programs/ 布局,便于相对引用 C_runtime 等)。 */
    private static final String PROG_SUBPATH = "programs/m_program_adaptive_tune";

    private static final String PROG_NAME = "m_program_adaptive_tune";

    /** 项目工作目录下的程序源位置:<workdir>/programs;workdir缺失时回退元数据目录。 */
    private File workProgramsDir(String projectId) throws IOException {
        try {
            EngineModels.EngineProject proj = store.getProject(projectId);
            if (proj != null && proj.getWorkdir() != null && !proj.getWorkdir().isEmpty()) {
                return new File(new File(proj.getWorkdir()), "programs");
            }
        } catch (IOException e) {
            log.warn("读取项目工作目录失败,程序源回退元数据目录: {}", projectId);
        }
        return new File(store.projectDir(projectId), "programs");
    }

    /**
     * 解析TC24程序源目录(只认两处):
     * 1. 用户项目工作目录 <workdir>/programs/m_program_adaptive_tune(创建项目时预置,用户可自备,优先);
     * 2. target/classes(IDE开发兜底)。
     */
    private File resolveTc24Source(String projectId) throws IOException {
        File user = new File(workProgramsDir(projectId), PROG_NAME);
        if (new File(user, "Start_TC24_00_Offline.m").isFile()) return user;
        // 配置的磁盘交付树(engine.r06.root)优先于内置资源
        File ext = deliveryProgramsDir();
        if (ext != null) {
            File extProg = new File(ext, PROG_NAME);
            if (new File(extProg, "Start_TC24_00_Offline.m").isFile()) return extProg;
        }
        String base = r06ProgramsBase();
        String[] classes = {
                "target/classes/" + base + "/" + PROG_NAME,
                "datamodelgov-server/target/classes/" + base + "/" + PROG_NAME
        };
        for (String c : classes) {
            File f = new File(c);
            if (new File(f, "Start_TC24_00_Offline.m").isFile()) return f;
        }
        return null;
    }

    /** 源不存在时从classpath(BOOT-INF/classes)预置到工作目录。 */
    private synchronized File ensureTc24Source(String projectId) throws IOException {
        File src = resolveTc24Source(projectId);
        if (src != null) return src;
        File dest = new File(workProgramsDir(projectId), PROG_NAME);
        log.info("TC24程序未在工作目录,从classpath预置: {} -> {}", "classpath", dest);
        extractClasspathProgram(dest);
        if (new File(dest, "Start_TC24_00_Offline.m").isFile()) return dest;
        throw new IOException("未找到TC24程序(workdir与classpath均无);请确认部署包含交付程序");
    }

    /**
     * 创建项目时预置TC24程序源:复制/解压到 <workdir>/programs/m_program_adaptive_tune
     * (已存在则跳过,不覆盖用户自备程序)。来源:工作区resources → target/classes → classpath。
     */
    public void provisionProgramForProject(String projectId) throws IOException {
        File target = new File(workProgramsDir(projectId), PROG_NAME);
        if (new File(target, "Start_TC24_00_Offline.m").isFile()) return; // 已有,不覆盖
        File src = resolveProgramSourceAny();
        if (src == null) {
            extractClasspathProgram(target);
        } else {
            copyRecursively(src.toPath(), target.toPath());
        }
        if (!new File(target, "Start_TC24_00_Offline.m").isFile()) {
            throw new IOException("TC24程序预置失败: 未形成可用入口 " + target);
        }
        log.info("TC24程序已预置到项目工作目录: {}", target);
    }

    /** 预置来源(打包资源优先):配置磁盘交付树 → 工作区resources → target/classes(r06-runtime工作副本体系已废除)。 */
    private File resolveProgramSourceAny() {
        File ext = deliveryProgramsDir();
        if (ext != null) {
            File extProg = new File(ext, PROG_NAME);
            if (extProg.isDirectory()) return extProg;
        }
        String base = r06ProgramsBase();
        String[] candidates = {
                "datamodelgov-server/src/main/resources/" + base + "/" + PROG_NAME,
                "src/main/resources/" + base + "/" + PROG_NAME,
                "target/classes/" + base + "/" + PROG_NAME,
                "datamodelgov-server/target/classes/" + base + "/" + PROG_NAME
        };
        for (String c : candidates) {
            File f = new File(c);
            if (f.isDirectory()) return f;
        }
        return null;
    }

    /** 从 classpath(含 Spring Boot fat jar 的 BOOT-INF/classes)解压 m_program_adaptive_tune 全部资源。 */
    private void extractClasspathProgram(File dest) throws IOException {
        org.springframework.core.io.support.PathMatchingResourcePatternResolver resolver =
                new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
        String pattern = "classpath*:" + r06ProgramsBase() + "/m_program_adaptive_tune/**/*";
        org.springframework.core.io.Resource[] resources = resolver.getResources(pattern);
        int count = 0;
        for (org.springframework.core.io.Resource r : resources) {
            String uri = r.getURI().toString();
            String marker = r06ProgramsBase() + "/m_program_adaptive_tune/";
            int idx = uri.indexOf(marker);
            if (idx < 0) continue;
            String rel = uri.substring(idx + marker.length());
            if (rel.endsWith("/")) continue;
            File out = new File(dest, rel);
            if (out.getName().isEmpty()) continue;
            Files.createDirectories(out.getParentFile().toPath());
            try (java.io.InputStream in = r.getInputStream()) {
                Files.copy(in, out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            count++;
        }
        if (count == 0) throw new IOException("classpath 中未找到 R06 程序资源: " + pattern);
        log.info("已从 classpath 解压 {} 个程序文件到 {}", count, dest);
    }

    /**
     * 启动辨识任务(异步):准备工作副本 → 生成适配器与配置 → MATLAB 执行 → 结果写回任务。
     */
    public ModelingTask runIdentification(ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        final java.util.concurrent.atomic.AtomicLong genRef =
                runGens.computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicLong());
        final long gen = genRef.incrementAndGet();
        task.setStatus(ModelingTask.ST_PREPARING);
        task.setStartedAt(System.currentTimeMillis()); // 辨识入口同样留执行痕迹(运行记录行在辨识完成后仍保留)
        task.setMessage("准备程序工作副本");
        task.setLogTail(new ArrayList<>());
        store.saveTask(task);
        logBuffers.put(key, new ArrayList<>());

        executor.submit(() -> {
            ModelingTaskRunner runner = null;
            try {
                File programCopy = ensureTc24Source(task.getProjectId());
                File workDir = store.taskWorkDir(task.getProjectId(), task.getId());
                File adapterDir = new File(workDir, "adapter");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
                File outputDir = new File(workDir, "output");
                if (!outputDir.exists() && !outputDir.mkdirs()) throw new IOException("无法创建输出目录");
                // 同 runId 重跑(重试/重新辨识)时追加时间戳,避免合同拒绝覆盖旧执行目录
                uniqueRunId(outputDir, task.getRunId(), task);
                File configFile = writeAdapterAndConfig(adapterDir, programCopy, task, outputDir);

                EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                // 准备期间受理了停止(代数已递增):放弃本次执行,保持已停止终态
                if (genRef.get() != gen) {
                    emitLog(key, "执行已在启动前被停止,放弃本次运行");
                    return;
                }
                t.setStatus(ModelingTask.ST_RUNNING);
                t.setStartedAt(System.currentTimeMillis());
                // 引擎无关文案:cpp 模式没有 MATLAB,logTail 里出现 MATLAB 字样会误导(用户明确要求)
                t.setMessage("系数辨识执行中");
                store.saveTask(t);
                emitLog(key, "调用辨识程序(Start_TC24_00_Offline), route=" + task.getRoute());

                runner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_task",
                        new Object[]{configFile.getAbsolutePath()},
                        new File(workDir, "run.log"), enginePool,
                        new MatlabFunctionRunner.ProgressCancellationSink() {
                            @Override
                            public void onProgress(String message) {
                                emitLog(key, message);
                            }

                            @Override
                            public boolean isCancellationRequested() {
                                // 安全停止走合同 stop_request(task='stop'),不走引擎取消
                                return false;
                            }
                        });
                running.put(key, runner);
                Object result = prepPayload(runner.run(), new File(adapterDir, "result.json"));

                // 手动停止受理即落终态;若期间已重新发起辨识(代数已变),旧执行不再写回,避免覆盖新一次运行
                if (genRef.get() != gen) {
                    emitLog(key, "旧执行已在安全点结束;检测到重新发起的辨识,结果写回跳过");
                    return;
                }
                t = store.getTask(task.getProjectId(), task.getId());
                t.setFinishedAt(System.currentTimeMillis());
                String status = extractStatus(result);
                if ("stopped".equals(status) || "partial".equals(status)) {
                    t.setStatus(ModelingTask.ST_STOPPED);
                    t.setMessage("已按安全点停止;检查点已保存,可重新发起辨识");
                    emitLog(key, "任务已安全停止");
                } else if ("failed".equals(status)) {
                    t.setStatus(ModelingTask.ST_FAILED);
                    t.setMessage("辨识程序返回失败,详见日志");
                    t.setErrorKind(ModelingTask.ERR_NUMERIC);
                    emitLog(key, "程序返回失败");
                } else {
                    t.setStatus(ModelingTask.ST_COMPLETED);
                    t.setMessage("辨识完成");
                    emitLog(key, "任务完成");
                }
                t.setResult(summarizeResult(result, outputDir));
                store.saveTask(t);

                // 结果结构化(仅成功/诊断完成):task='read' 回读 result_view.mat,
                // 生成前端曲线、节点表、逐通道误差所需的明细 JSON(01-06/01-07)
                if (ModelingTask.ST_COMPLETED.equals(t.getStatus())) {
                    try {
                        File detail = readResultDetail(task.getProjectId(), outputDir, t.getRunId(),
                                "dmg_result_detail.json", DETAIL_FIELDS_IDENTIFY);
                        if (detail != null && detail.exists()) {
                            t = store.getTask(task.getProjectId(), task.getId());
                            t.setResultDetailFile(detail.getAbsolutePath());
                            store.saveTask(t);
                            emitLog(key, "结果明细已生成(曲线与节点表可浏览)");
                        } else {
                            emitLog(key, "未找到 result_view.mat 或 C++ 结构化明细,结果明细跳过");
                        }
                    } catch (Exception re) {
                        emitLog(key, "结果明细生成失败(不影响辨识结果): " + re.getMessage());
                    }
                }
            } catch (Exception e) {
                log.error("TC24 任务执行失败: {}", key, e);
                if (genRef.get() != gen) {
                    emitLog(key, "旧执行失败;检测到重新发起的辨识,状态写回跳过");
                } else {
                    try {
                        EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                        t.setStatus(ModelingTask.ST_FAILED);
                        t.setFinishedAt(System.currentTimeMillis());
                        String rawMsg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        t.setMessage(MatlabErrorDiagnostics.decorate(rawMsg));
                        t.setErrorKind(classifyError(rawMsg));
                        store.saveTask(t);
                    } catch (IOException io) {
                        log.error("任务状态写回失败", io);
                    }
                    emitLog(key, "任务失败: " + e.getMessage());
                }
            } finally {
                // 两参 remove:重新发起后 running 里已映射到新执行的 runner,不能误删
                if (runner != null) running.remove(key, runner);
            }
        });
        return task;
    }

    /**
     * 取消UQ评估:引擎runner协作取消(requestCancel),准备阶段则记pending待执行体检查。
     * 取消受理即落终态(FAILED+已取消),前端轮询立刻回到可重新发起的状态;
     * MATLAB侧在最近的协作检查点退出,catch里幂等重写同一状态,不产生二次影响。
     */
    /**
     * 服务重启后陈旧UQ状态对账:running 无登记且无挂起取消、uqStatus 仍是执行态 → 重置为 FAILED(会话中断)。
     * /status 轮询时调用,与 F3 通道 reconcileStaleUq 同一口径,避免前端永远显示"执行中"。
     */
    public boolean reconcileStaleUq(EngineModels.ModelingTask task) {
        final String taskId = task.getId();
        String st = task.getUqStatus();
        if (!"EXECUTING".equals(st) && !"PREPARING".equals(st)) return false;
        if (running.get(taskId + ":uq") != null) return false; // 真在跑,不动
        if (Boolean.TRUE.equals(uqCancelPending.get(taskId + ":uq"))) return false; // 已挂起取消,交给执行线程落终态
        // 启动保护窗:UQ 受理后先落 PREPARING 再准备程序副本/配置(数十秒),此间 runner 尚未注册;
        // 若此时 /status 轮询进来,reconcile 会把"真在准备"误判为会话中断。真正的陈旧状态是
        // 服务重启遗留,开始时间必在过去;故启动后 10 分钟内的执行态不动。
        // 开始时间优先 task.uqStartedAt,缺失时用同 runId 的 UqRecord.startedAt 兜底;两者都缺
        // 视为无法判定新鲜度,按"新发起"跳过对账(宁可晚重置,不可误杀刚发起的评估)。
        Long startedAt = task.getUqStartedAt();
        if (startedAt == null) startedAt = uqStartedAtFromRecord(task);
        if (startedAt == null || System.currentTimeMillis() - startedAt < 10 * 60 * 1000L) return false;
        try {
            EngineModels.ModelingTask tk = store.getTask(task.getProjectId(), taskId);
            if (tk != null && ("EXECUTING".equals(tk.getUqStatus()) || "PREPARING".equals(tk.getUqStatus()))) {
                long now = System.currentTimeMillis();
                tk.setUqStatus("FAILED");
                tk.setUqFinishedAt(now);
                tk.setUqMessage("评估会话已中断(服务重启或异常退出),状态已重置;可重新发起评估");
                store.saveTask(tk);
                task.setUqStatus("FAILED");
                task.setUqMessage(tk.getUqMessage());
                return true;
            }
        } catch (IOException ignore) { }
        return false;
    }

    /** task 档案缺 uqStartedAt 时,从同 runId 的UQ记录取开始时间为对账保护窗兜底。 */
    private Long uqStartedAtFromRecord(EngineModels.ModelingTask task) {
        if (task.getUqRunId() == null || task.getUqRunId().isEmpty()) return null;
        try {
            for (EngineModels.UqRecord r : store.listUqRecords(task.getProjectId())) {
                if (task.getUqRunId().equals(r.getRunId()) && r.getStartedAt() != null) {
                    return r.getStartedAt();
                }
            }
        } catch (Exception ignore) { }
        return null;
    }

    public boolean requestUqCancel(String projectId, String taskId) {
        try {
            EngineModels.ModelingTask t = store.getTask(projectId, taskId);
            if (t == null) return false;
            String uqStatus = t.getUqStatus();
            if (!"EXECUTING".equals(uqStatus) && !"PREPARING".equals(uqStatus)) return false;
            ModelingTaskRunner runner = running.get(taskId + ":uq");
            if (runner != null) {
                runner.requestCancel();
                emitLog(taskId, "已请求取消UQ评估;程序将在最近检查点退出");
            } else {
                uqCancelPending.put(taskId + ":uq", true);
                emitLog(taskId, "已请求取消UQ评估(准备阶段)");
            }
            long now = System.currentTimeMillis();
            t.setUqStatus("FAILED");
            t.setUqFinishedAt(now);
            t.setUqMessage("已手动取消评估;结果不保存,可重新发起");
            store.saveTask(t);
            UqRecord rec = null;
            for (UqRecord r : store.listUqRecords(projectId)) {
                if (taskId.equals(r.getTaskId()) && UqRecord.ST_EXECUTING.equals(r.getStatus())) { rec = r; break; }
            }
            if (rec != null) {
                rec.setStatus(UqRecord.ST_FAILED);
                rec.setFinishedAt(now);
                rec.setMessage("已手动取消评估");
                store.saveUqRecord(rec);
            }
            return true;
        } catch (IOException e) {
            log.warn("UQ取消状态写回失败", e);
            return false;
        }
    }

    /**
     * 请求停止(合同路径):通过引擎调用 Start_TC24_00_Offline(task='stop'),
     * 由 sht_tc24_run_control 在 {outputDirectory}/run_control/ 落 stop_request,
     * 运行中的辨识在最近安全点保存检查点后结束;不强制中断引擎。
     * 受理即落终态(与取消UQ评估同逻辑):立即置 STOPPED,前端马上回到可重新辨识页面;
     * 运行中程序在最近安全点退出后,旧执行按代数守卫不再重复写回状态。
     */
    public boolean requestStop(String projectId, String taskId) {
        try {
            EngineModels.ModelingTask t = store.getTask(projectId, taskId);
            if (t == null) return false;
            String st = t.getStatus();
            boolean busy = ModelingTask.ST_RUNNING.equals(st) || ModelingTask.ST_PREPARING.equals(st)
                    || ModelingTask.ST_STOP_REQUESTED.equals(st);
            if (!busy) return false;
            // 受理即落终态(与取消UQ评估同逻辑):立即置 STOPPED,前端马上回到可重新辨识页面;
            // 同时递增运行代数,使在跑/准备中的执行过期,不再写回状态
            runGens.computeIfAbsent(taskId, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
            t.setStatus(ModelingTask.ST_STOPPED);
            t.setFinishedAt(System.currentTimeMillis());
            t.setMessage("已手动停止;可重新发起辨识");
            store.saveTask(t);
            if (running.get(taskId) == null) {
                // 无在跑引擎执行(如服务重启遗留的RUNNING状态):状态已自愈为已停止,无需写stop_request
                emitLog(taskId, "任务无在跑执行,已直接标记为停止");
                return true;
            }
            emitLog(taskId, "已提交安全停止请求(task=stop);程序将在最近安全点结束");
        } catch (IOException e) {
            log.warn("停止状态写回失败", e);
            return false;
        }
        executor.submit(() -> {
            try {
                File workDir = store.taskWorkDir(projectId, taskId);
                File outputDir = new File(workDir, "output");
                File programCopy = ensureTc24Source(projectId);
                File adapterDir = new File(workDir, "adapter");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");

                // C++ 引擎模式:直接按 RunControl 契约写 {outputDirectory}/run_control/stop_request.json,
                // 运行中的 C++ 辨识在最近安全点保存检查点后协同退出;无需 MATLAB 适配器。
                if (modelingRunnerFactory.cppActive()) {
                    File ctrl = new File(outputDir, "run_control");
                    if (!ctrl.exists() && !ctrl.mkdirs()) throw new IOException("无法创建运行控制目录: " + ctrl);
                    Map<String, Object> req = new LinkedHashMap<>();
                    req.put("requestedAt", java.time.Instant.now().toString());
                    req.put("reason", "operator_stop");
                    File f = new File(ctrl, "stop_request.json");
                    File tmp = new File(ctrl, "stop_request.json.tmp");
                    com.fasterxml.jackson.databind.ObjectMapper som = new com.fasterxml.jackson.databind.ObjectMapper();
                    Files.write(tmp.toPath(), som.writeValueAsBytes(req));
                    Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    emitLog(taskId, "安全停止请求已写入C++运行控制目录: " + f.getAbsolutePath());
                    return;
                }

                StringBuilder m = new StringBuilder();
                m.append("function r = dmg_tc24_stop(configFile)\n");
                m.append("c = jsondecode(fileread(configFile));\n");
                m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
                m.append("rehash;\n");
                // 返回值可能含 table,不能跨引擎;丢弃并返回固定标记
                m.append("Start_TC24_00_Offline(struct('task','stop','directory',c.directory));\n");
                m.append("r = 'ok';\n");
                m.append("end\n");
                Files.write(new File(adapterDir, "dmg_tc24_stop.m").toPath(),
                        com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

                Map<String, Object> cfg = new LinkedHashMap<>();
                cfg.put("directory", outputDir.getAbsolutePath().replace('\\', '/'));
                File configFile = new File(adapterDir, "stop-config.json");
                com.fasterxml.jackson.databind.ObjectMapper stopOm = new com.fasterxml.jackson.databind.ObjectMapper();
                stopOm.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
                Files.write(configFile.toPath(),
                        stopOm.writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));

                ModelingTaskRunner stopRunner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_stop",
                        new Object[]{configFile.getAbsolutePath()},
                        new File(workDir, "stop.log"), enginePool,
                        new MatlabFunctionRunner.ProgressCancellationSink() {
                            @Override public void onProgress(String message) { emitLog(taskId, message); }
                            @Override public boolean isCancellationRequested() { return false; }
                        });
                stopRunner.run();
                emitLog(taskId, "安全停止请求已写入运行控制目录");
            } catch (Exception e) {
                log.warn("TC24 合同停止请求失败(任务可能已自行结束): {}", taskId, e);
            }
        });
        return true;
    }

    public List<String> logTail(String taskId) {
        List<String> buf = logBuffers.get(taskId);
        return buf == null ? new ArrayList<>() : new ArrayList<>(buf);
    }

    /**
     * 订阅UQ评估日志流(SSE)。
     * 建立连接时先回放缓冲中已有的日志行(页面刷新后不丢历史),之后每次emitLog实时推送。
     */
    public void subscribeUqLogs(String taskId, SseEmitter emitter) {
        uqLogEmitters.put(taskId, emitter);

        try {
            List<String> buf = logBuffers.get(taskId);
            if (buf != null) {
                synchronized (buf) {
                    for (String line : buf) {
                        emitter.send(SseEmitter.event().data(line));
                    }
                }
            }
            if (buf == null || buf.isEmpty()) {
                emitter.send(SseEmitter.event().data("[系统] 已连接UQ日志流,等待程序输出..."));
            }
        } catch (Exception e) {
            log.warn("UQ日志回放失败: {}", taskId, e);
            uqLogEmitters.remove(taskId);
            try { emitter.complete(); } catch (Exception ignore) { }
        }
    }

    /* ---------- 结果结构化(task='read' 回读,白名单子集) ---------- */

    /** 辨识明细白名单(对应 sht_tc24_result_view identification 视图;曲线/节点表/误差/耗时) */
    private static final String[] DETAIL_FIELDS_IDENTIFY = {
            "kind", "status", "runId", "route", "message", "fuelBiasUnit",
            "parameterClassTable", "scheduleNodeTable", "finalSchedule", "groupEstimateTable",
            "predictionTrainingTable", "predictionTestTable",
            "baseline", "final", "acceptance", "residualStatistics", "timing", "execution"
    };

    /**
     * 回读 {outputDir}/{runId}/result_view.mat,生成明细 JSON。
     * @param fields 白名单字段;null 时由适配器保留顶层全部标量/表字段(Excel 视图用 parameterTable)
     */
    private File readResultDetail(String projectId, File outputDir, String runId, String detailFileName,
                                  String[] fields) throws IOException {
        File sessionDir = new File(outputDir, runId == null ? "" : runId);
        File viewMat = new File(sessionDir, "result_view.mat");
        if (!viewMat.exists()) {
            // 兼容 session.directory 直接落在 outputDir 的情形
            File alt = new File(outputDir, "result_view.mat");
            if (alt.exists()) {
                viewMat = alt;
            } else {
                // C++ 引擎(arrive from dmg-worker)已直接写出结构化明细 JSON,无需 MATLAB read 适配器。
                // 字段与 result_view 回读视图同构(节点表/预测表/残差/耗时),直接取用。
                File cpp = new File(sessionDir, detailFileName);
                if (!cpp.isFile()) cpp = new File(outputDir, detailFileName);
                if (cpp.isFile()) {
                    log.info("复用 C++ 结构化结果明细: {}", cpp);
                    return cpp;
                }
                return null;
            }
        }
        File out = new File(viewMat.getParentFile(), detailFileName);
        return runReadAdapter(viewMat.getAbsolutePath(), out, fields, projectId, null) ? out : null;
    }

    /** 回读交付 Excel(UQ parameterTable 视图)生成明细 JSON。 */
    public File readExcelDetail(String projectId, File excel, File out) throws IOException {
        return readExcelDetailVerbose(projectId, excel, out, null);
    }

    /**
     * 带根因透出的回读:errorOut 非空时,失败根因(MATLAB断言消息/异常message)写回调用方,
     * 供接口响应直接给出可读原因;堆栈仍由内部 log.warn 全量打印。
     */
    public File readExcelDetailVerbose(String projectId, File excel, File out, StringBuilder errorOut)
            throws IOException {
        // F3系列交付(自演化局部D / 稳态飞参R1):Manifest是F34自己的合同,TC24通用回读器会报
        // "Manifest缺少schema_version或route"。改用Java POI直接读Excel,产出同构parameterTable,
        // 彻底绕开MATLAB reader(避免DLL/编码/table列数问题)。局部D若POI失败再回退MATLAB适配器。
        if (F3DeliveryDetailReader.isLocalDDelivery(excel)) {
            if (F3DeliveryDetailReader.read(excel, out, errorOut, null)) return out;
            log.warn("F3局部D交付POI回读失败,回退MATLAB适配器: {}", excel);
            if (errorOut != null) errorOut.setLength(0);
            return runF34DReadAdapter(excel.getAbsolutePath(), out, errorOut, projectId) ? out : null;
        }
        if (F3DeliveryDetailReader.isR1Delivery(excel)) {
            return F3DeliveryDetailReader.read(excel, out, errorOut, null) ? out : null;
        }
        // C++ F-07-F3 UQ 交付(3p4_r1_uq_delivery*.xlsx):ParameterSummary 是
        // SHT_F34_R1_DELIVERY_V1 的 mean/std/q025/q50/q975 列,不是 MATLAB 的 method_c_* 列。
        // 走专用 POI 直读,避免落到 dmg_tc24_read / MATLAB 适配器(engine.mode=cpp 时必然失败)。
        if (F3DeliveryDetailReader.isCppR1Delivery(excel)) {
            return F3DeliveryDetailReader.read(excel, out, errorOut, null) ? out : null;
        }
        // 兼容旧探测(workbook.xml含LocalDistribution组合但POI列探测未命中)
        if (isF34MethodDDelivery(excel)) {
            return runF34DReadAdapter(excel.getAbsolutePath(), out, errorOut, projectId) ? out : null;
        }
        // TC27 UQ交付(tc27_uq_*/tc27_deterministic_*):Manifest结构与TC24不同,须用TC27专用读取器。
        // 零MATLAB:Java POI 直读(零引擎依赖)优先,失败回退 MATLAB 适配器。
        String name = excel.getName().toLowerCase();
        if (name.startsWith("tc27_uq_") || name.startsWith("tc27_deterministic_")
                || Tc27DeliveryDetailReader.isTc27Delivery(excel)) {
            if (Tc27DeliveryDetailReader.read(excel, out, errorOut)) return out;
            log.warn("TC27交付POI回读失败,回退MATLAB适配器: {} ({})", excel, errorOut);
            if (errorOut != null) errorOut.setLength(0);
            return runTc27ReadAdapter(excel.getAbsolutePath(), out, projectId, errorOut) ? out : null;
        }
        // TC24 C++ UQ交付(posterior_*.xlsx):C++ 任务在 run 目录写有 <runId>_dmg_uq_detail.json
        // (含 parameterTable),直接取用,零引擎依赖;不存在再走 MATLAB 适配器。
        if (name.startsWith("posterior_") || name.startsWith("2p4_")) {
            File cppDetail = findSiblingUqDetail(excel);
            if (cppDetail != null) {
                try {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    Files.copy(cppDetail.toPath(), out.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return out;
                } catch (IOException ce) {
                    log.warn("C++ UQ明细JSON复用失败,回退MATLAB适配器: {}", ce.getMessage());
                }
            }
        }
        return runReadAdapter(excel.getAbsolutePath(), out, null, projectId, errorOut) ? out : null;
    }

    /** 查找 C++ UQ 任务写出的明细 JSON(交付Excel的父目录与祖父目录下 <runId>_dmg_uq_detail.json)。 */
    private File findSiblingUqDetail(File excel) {
        File dir = excel.getParentFile();
        String suffix = "_dmg_uq_detail.json";
        for (int up = 0; up < 2 && dir != null; up++) {
            File[] list = dir.listFiles((d, fn) -> fn.endsWith(suffix));
            if (list != null && list.length > 0) {
                File best = list[0];
                for (File f : list) {
                    if (f.lastModified() > best.lastModified()) best = f;
                }
                return best;
            }
            dir = dir.getParentFile();
        }
        return null;
    }

    /** F34局部D交付探测:xlsx 的 sheet 名同时含 LocalDistribution/ParameterDictionary/ShapeNodeMap
     *  (sht_f34_method_d_artifacts 写出的工件;TC24/TC27 交付无此组合)。 */
    private boolean isF34MethodDDelivery(File excel) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(excel)) {
            java.util.zip.ZipEntry entry = zip.getEntry("xl/workbook.xml");
            if (entry == null) return false;
            String wb = org.apache.commons.io.IOUtils.toString(
                    zip.getInputStream(entry), StandardCharsets.UTF_8);
            return wb.contains("LocalDistribution") && wb.contains("ParameterDictionary")
                    && wb.contains("ShapeNodeMap");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * F34局部D交付回读:走交付包自带免DLL的 sht_f34_method_d_artifacts('inspect',file,'') 只读入口
     * (local_read 不校验运行资产、不打开DLL),产出与TC24 UQ明细同构的 parameterTable。
     * 语义:局部高斯边缘近似——中位数=后验均值(theta空间);q05–q95=边缘95%区间(±1.959964σ);
     * 点估计=参考基线(ParameterDictionary.center_value,即theta=0);区间说明经 intervalNote 传给前端。
     */
    private boolean runF34DReadAdapter(String resultFile, File detailOut, StringBuilder errorOut,
                                       String projectId) throws IOException {
        if (detailOut.exists()) return true; // 已生成过,直接复用
        if (modelingRunnerFactory.cppActive()) {
            String msg = "engine.mode=cpp 不支持 MATLAB 回读适配器 dmg_f34_d_read;"
                    + "局部D交付应由 Java POI 直读(F3DeliveryDetailReader),POI 失败时无 MATLAB 兜底";
            if (errorOut != null) errorOut.append(msg);
            throw new IOException(msg);
        }
        try {
            File programCopy = ensureTc24Source(projectId);
            File adapterDir = new File(System.getProperty("java.io.tmpdir"), "datamodelgov-read-adapter");
            if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建回读适配器目录");
            StringBuilder m = new StringBuilder();
            m.append("function r = dmg_f34_d_read(configFile)\n");
            m.append("c = jsondecode(fileread(configFile));\n");
            m.append("addpath('").append(programCopy.getAbsolutePath().replace(File.separatorChar, '/'))
                    .append("', '-begin');\n");
            m.append("rehash;\n");
            m.append("pkg = sht_f34_method_d_artifacts('inspect', c.resultFile, '');\n");
            m.append("p = pkg.context.parameterContract;\n");
            m.append("d = pkg.distribution;\n");
            m.append("n = double(d.explicitDimension);\n");
            m.append("map = double(d.jointMean(1:n));\n");
            m.append("sd = sqrt(max(diag(double(d.jointCovariance(1:n,1:n))),0));\n");
            m.append("z95 = 1.959963984540054;\n");
            m.append("pe = nan(n,1);\n");
            m.append("if ismember('center_value',p.Properties.VariableNames), pe = double(p.center_value); end\n");
            m.append("unit = strings(n,1); pname = strings(n,1);\n");
            m.append("if ismember('unit',p.Properties.VariableNames), unit = string(p.unit); end\n");
            m.append("if ismember('name',p.Properties.VariableNames), pname = string(p.name); end\n");
            // 9个数据列必须配9个VariableNames(原8个导致MATLAB table报"每个变量必须有一个名称"):
            // parameter=参数名(前端0415按parameter列展示),parameter_id=合同id,其余语义不变。
            m.append("T = table(cellstr(pname),cellstr(string(p.parameter_id)),cellstr(unit),pe,map, ...\n");
            m.append("    map-z95.*sd,map+z95.*sd,double(p.lower_bound),double(p.upper_bound), ...\n");
            m.append("    'VariableNames',{'parameter','parameter_id','unit','point_estimate','median','q05','q95', ...\n");
            m.append("    'lower_bound','upper_bound'});\n");
            m.append("man = readtable(c.resultFile,'Sheet','Manifest','PreserveVariableNames',true);\n");
            m.append("mf = struct();\n");
            m.append("fns = man.Properties.VariableNames;\n");
            m.append("for k = 1:numel(fns)\n");
            m.append("    col = man.(fns{k});\n");
            m.append("    if numel(col) >= 1 && iscell(col), mf.(fns{k}) = char(string(col{1,1}));\n");
            m.append("    elseif numel(col) >= 1, mf.(fns{k}) = char(string(col(1,1))); end\n");
            m.append("end\n");
            m.append("view = struct('kind','f34_local_d_delivery', ...\n");
            m.append("    'parameterTable',table2struct(T),'message',c.intervalNote, ...\n");
            m.append("    'delivery',struct('manifest',mf,'workbookFile',c.resultFile, ...\n");
            m.append("    'converged',logical(d.converged), ...\n");
            m.append("    'qualityLevel',cellstr(string(d.qualityLevel)), ...\n");
            m.append("    'intervalInterpretation',cellstr(string(d.intervalInterpretation))));\n");
            m.append("payload = jsonencode(view);\n");
            m.append("fid = fopen(c.detailFile, 'w', 'n', 'UTF-8');\n");
            m.append("fwrite(fid, payload, 'char');\n");
            m.append("fclose(fid);\n");
            m.append("r = 'ok';\n");
            m.append("end\n");
            Files.write(new File(adapterDir, "dmg_f34_d_read.m").toPath(),
                    com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("resultFile", resultFile.replace(File.separatorChar, '/'));
            cfg.put("detailFile", detailOut.getAbsolutePath().replace(File.separatorChar, '/'));
            // 中文说明经 config JSON 传入(ESCAPE_NON_ASCII 转义),避免 .m 文件编码问题
            cfg.put("intervalNote", "局部D高斯近似交付:中位数与q05–q95为局部后验(相对参考中心的修正量空间,"
                    + "q05–q95为边缘95%区间±1.96σ);黑色点=参数合同参考中心(center_value);"
                    + "lower_bound/upper_bound为交付参数合同的物理边界;区间越窄=该参数辨识越充分。"
                    + "完整局部联合矩见交付Excel的LocalDistribution表。");
            File configFile = new File(adapterDir, "f34-read-config.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(configFile.toPath(), om.writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));
            ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_f34_d_read",
                    new Object[]{configFile.getAbsolutePath()},
                    new File(adapterDir, "f34-read.log"), enginePool,
                    new MatlabFunctionRunner.ProgressCancellationSink() {
                        @Override public void onProgress(String message) { MatlabLogRing.append(message); }
                        @Override public boolean isCancellationRequested() { return false; }
                    });
            runner.run();
            return detailOut.exists();
        } catch (Exception e) {
            if (errorOut != null) {
                errorOut.append(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            log.warn("F34局部D交付明细回读失败: {}", resultFile, e);
            return false;
        }
    }

    /** 生成并执行 task='read' 适配器;fields 非空时只保留白名单顶层字段。 */
    private boolean runReadAdapter(String resultFile, File detailOut, String[] fields, String projectId,
                                   StringBuilder errorOut) throws IOException {
        if (detailOut.exists()) return true; // 已生成过,直接复用
        if (modelingRunnerFactory.cppActive()) {
            String msg = "engine.mode=cpp 不支持 MATLAB 回读适配器 dmg_tc24_read;"
                    + "result_view.mat 为 MATLAB 专属产物,请使用 C++ 结构化明细JSON(dmg_result_detail.json)";
            if (errorOut != null) errorOut.append(msg);
            throw new IOException(msg);
        }
        try {
            File programCopy = ensureTc24Source(projectId);
            File adapterDir = new File(System.getProperty("java.io.tmpdir"), "datamodelgov-read-adapter");
            if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建回读适配器目录");

            String keep = "[]";
            if (fields != null) {
                StringBuilder sb = new StringBuilder("{");
                for (int i = 0; i < fields.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append('\'').append(fields[i]).append('\'');
                }
                sb.append('}');
                keep = sb.toString();
            }

            StringBuilder m = new StringBuilder();
            m.append("function r = dmg_tc24_read(configFile)\n");
            m.append("c = jsondecode(fileread(configFile));\n");
            m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
            m.append("rehash;\n");
            m.append("view = Start_TC24_00_Offline(struct('task','read','resultFile',c.resultFile));\n");
            m.append("view = dmg_jsonable_view(view);\n");
            m.append("keep = ").append(keep).append(";\n");
            m.append("if ~isempty(keep)\n");
            m.append("    v = struct(); f = fieldnames(view);\n");
            m.append("    for i = 1:numel(f)\n");
            m.append("        if any(strcmp(f{i}, keep)), v.(f{i}) = view.(f{i}); end\n");
            m.append("    end\n");
            m.append("    view = v;\n");
            m.append("end\n");
            m.append("payload = jsonencode(view);\n");
            m.append("fid = fopen(c.detailFile, 'w', 'n', 'UTF-8');\n");
            m.append("fwrite(fid, payload, 'char');\n");
            m.append("fclose(fid);\n");
            m.append("r = 'ok';\n");
            m.append("end\n");
            // 表→struct 转换(比 dmg_jsonable 多处理缺失值与非标量)
            m.append("function s = dmg_jsonable_view(v)\n");
            m.append("if isa(v,'table')\n");
            m.append("    s = dmg_jsonable_view(table2struct(v));\n");
            m.append("elseif isstruct(v)\n");
            m.append("    s = v; f = fieldnames(s);\n");
            m.append("    for i = 1:numel(s)\n");
            m.append("        for j = 1:numel(f)\n");
            m.append("            s(i).(f{j}) = dmg_jsonable_view(s(i).(f{j}));\n");
            m.append("        end\n");
            m.append("    end\n");
            m.append("elseif iscell(v)\n");
            m.append("    for i = 1:numel(v), v{i} = dmg_jsonable_view(v{i}); end\n");
            m.append("    s = v;\n");
            m.append("elseif isstring(v)\n");
            m.append("    s = char(v);\n");
            m.append("else\n");
            m.append("    s = v;\n");
            m.append("end\n");
            m.append("end\n");
            Files.write(new File(adapterDir, "dmg_tc24_read.m").toPath(),
                    com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("resultFile", resultFile.replace('\\', '/'));
            cfg.put("detailFile", detailOut.getAbsolutePath().replace('\\', '/'));
            File configFile = new File(adapterDir, "read-config.json");
            Files.write(configFile.toPath(),
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));

            ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_read",
                    new Object[]{configFile.getAbsolutePath()},
                    new File(adapterDir, "read.log"), enginePool,
                    new MatlabFunctionRunner.ProgressCancellationSink() {
                        @Override public void onProgress(String message) { MatlabLogRing.append(message); }
                        @Override public boolean isCancellationRequested() { return false; }
                    });
            runner.run();
            return detailOut.exists();
        } catch (Exception e) {
            if (errorOut != null) {
                errorOut.append(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            log.warn("结果明细回读失败: {}", resultFile, e);
            return false;
        }
    }

    /** 错误分类(图01-16):环境/原生库、交付写盘与数值问题分开呈现。 */
    private String classifyError(String message) {
        if (MatlabErrorDiagnostics.isEnvironmentFailure(message)) return ModelingTask.ERR_ENV;
        String lower = message == null ? "" : message.toLowerCase();
        if (lower.contains("excel") || lower.contains("save") || lower.contains("write")
                || lower.contains("export") || lower.contains("deliver") || lower.contains("disk")
                || lower.contains("保存") || lower.contains("写")) {
            return ModelingTask.ERR_SAVE;
        }
        return ModelingTask.ERR_NUMERIC;
    }

    /**
     * 可选UQ评估(F-07-TC24):Start_TC24_00_Offline(task='uq',method=B|C|D),
     * options 走 sht_tc24_b_config 集中默认(particleCount 允许 512/1024);runId 带 tc24_ 前缀;
     * 结果另存 uq-output,不覆盖确定性辨识结果。完成后登记 UqRecord 并关联到模型成果。
     */
    public UqRecord runUq(ModelingTask task, String method, String deterministicWorkbook,
                          Integer particleCount, String modelAssetId) throws IOException {
        final String key = task.getId();
        final UqRecord record = new UqRecord();
        record.setProjectId(task.getProjectId());
        record.setTaskId(task.getId());
        record.setModelAssetId(modelAssetId);
        record.setMethod(method);
        record.setParticleCount(particleCount);
        record.setStatus(UqRecord.ST_EXECUTING);
        record.setMessage("准备UQ程序工作副本");
        String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
        record.setRunId("tc24_" + method.toLowerCase() + "_" + ts);
        record.setStartedAt(System.currentTimeMillis());
        store.saveUqRecord(record);

        task.setUqStatus("PREPARING");
        task.setUqMessage("准备UQ程序工作副本");
        task.setUqRunId(record.getRunId());
        // 与 F3 两条 UQ 路径对齐:入口即落 uqStartedAt,否则前端首次/status轮询时
        // reconcileStaleUq 用旧值/null 判定保护窗失效,把刚发起的评估误判为"会话中断"。
        task.setUqStartedAt(System.currentTimeMillis());
        store.saveTask(task);
        // UQ 日志缓冲:emitLog 依赖它,缺了日志会被静默丢弃(前端只见"等待日志输出...")
        logBuffers.put(key, new ArrayList<>());
        uqCancelPending.remove(key + ":uq");
        emitLog(key, "发起UQ评估: method=" + method + ", runId=" + record.getRunId());

        final String m = method;
        executor.submit(() -> {
            ModelingTaskRunner runner = null;
            try {
                File programCopy = ensureTc24Source(task.getProjectId());
                File workDir = store.taskWorkDir(task.getProjectId(), task.getId());
                File adapterDir = new File(workDir, "adapter");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
                File uqOutputDir = new File(workDir, "uq-output");
                if (!uqOutputDir.exists() && !uqOutputDir.mkdirs()) throw new IOException("无法创建UQ输出目录");
                File configFile = writeUqAdapterAndConfig(adapterDir, programCopy, task, m,
                        deterministicWorkbook, uqOutputDir, particleCount);

                UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                fresh.setStatus(UqRecord.ST_EXECUTING);
                fresh.setMessage("UQ 评估执行中(方法 " + m + ")");
                store.saveUqRecord(fresh);
                EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                t.setUqStatus("EXECUTING");
                t.setUqMessage("UQ 评估执行中(方法 " + m + ")");
                t.setUqStartedAt(System.currentTimeMillis());
                store.saveTask(t);
                emitLog(key, "调用UQ评估程序(Start_TC24_00_Offline), task=uq, method=" + m);

                // 准备阶段(引擎runner尚未注册)收到取消请求:直接以取消结束
                if (uqCancelPending.remove(key + ":uq") != null) {
                    throw new java.util.concurrent.CancellationException("已在准备阶段取消");
                }
                runner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_task",
                        new Object[]{configFile.getAbsolutePath()},
                        new File(workDir, "uq-run.log"), enginePool,
                        new MatlabFunctionRunner.ProgressCancellationSink() {
                            @Override public void onProgress(String message) { emitLog(key, message); }
                            @Override public boolean isCancellationRequested() { return false; }
                        });
                running.put(key + ":uq", runner);
                if (uqCancelPending.remove(key + ":uq") != null) {
                    runner.requestCancel();
                    throw new java.util.concurrent.CancellationException("已在启动阶段取消");
                }
                Object result = invokeUqWithDllDetour(runner, adapterDir, configFile, workDir,
                        programCopy, key, "uq");

                t = store.getTask(task.getProjectId(), task.getId());
                t.setUqFinishedAt(System.currentTimeMillis());
                String status = extractStatus(result);
                fresh = store.getUqRecord(record.getProjectId(), record.getId());
                fresh.setFinishedAt(System.currentTimeMillis());
                File delivery = findUqDeliveryExcel(uqOutputDir, fresh.getRunId());
                // 先落常规摘要，失败时再由 applyUqFailure 并入结构化诊断(两者合并在同一个 uqResult)
                t.setUqResult(summarizeResult(result, uqOutputDir));
                if ("failed".equals(status)) {
                    // 失败原因必须能从 status 接口直接读到，不能只留「详见日志」
                    applyUqFailure(t, fresh, m, key, uqOutputDir, fresh.getRunId(), "UQ程序返回失败");
                } else {
                    t.setUqStatus("COMPLETED");
                    t.setUqMessage("UQ评估完成;结果另存,不覆盖确定性估计值");
                    fresh.setStatus(UqRecord.ST_COMPLETED);
                    fresh.setMessage("UQ评估完成;结果另存,不覆盖确定性估计值");
                    fresh.setDeliveryFile(delivery != null ? delivery.getAbsolutePath() : null);
                }
                store.saveTask(t);
                store.saveUqRecord(fresh);

                // 交付 Excel 关联到模型成果(02-05:一份模型可多份UQ)
                if (modelAssetId != null && !modelAssetId.isEmpty() && delivery != null) {
                    linkUqToModel(task.getProjectId(), modelAssetId, fresh.getId());
                }

                // 结果结构化:回读交付 Excel 的参数区间表(01-09)
                if (fresh.getDeliveryFile() != null) {
                    try {
                        File detail2 = readExcelDetail(task.getProjectId(), new File(fresh.getDeliveryFile()),
                                new File(uqOutputDir, fresh.getRunId() + "_dmg_uq_detail.json"));
                        if (detail2 != null && detail2.exists()) {
                            fresh = store.getUqRecord(record.getProjectId(), record.getId());
                            fresh.setDetailFile(detail2.getAbsolutePath());
                            store.saveUqRecord(fresh);
                            emitLog(key, "UQ结果明细已生成(参数区间表可浏览)");
                        }
                    } catch (Exception re) {
                        emitLog(key, "UQ结果明细生成失败(不影响评估结果): " + re.getMessage());
                    }
                }
                emitLog(key, "UQ评估结束: " + fresh.getStatus());
            } catch (java.util.concurrent.CancellationException ce) {
                // 协作取消(requestCancel):用户主动取消,不计为程序失败
                log.info("TC24 UQ被用户取消: {}", key);
                try {
                    EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                    t.setUqStatus("FAILED");
                    t.setUqFinishedAt(System.currentTimeMillis());
                    t.setUqMessage("已手动取消评估;结果不保存,可重新发起");
                    store.saveTask(t);
                    UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                    fresh.setStatus(UqRecord.ST_FAILED);
                    fresh.setFinishedAt(System.currentTimeMillis());
                    fresh.setMessage("已手动取消评估");
                    store.saveUqRecord(fresh);
                } catch (IOException io) {
                    log.error("UQ取消状态写回失败", io);
                }
                emitLog(key, "UQ评估已被用户取消");
            } catch (Exception e) {
                log.error("TC24 UQ执行失败: {}", key, e);
                try {
                    EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                    t.setUqFinishedAt(System.currentTimeMillis());
                    UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                    fresh.setFinishedAt(System.currentTimeMillis());
                    applyUqFailure(t, fresh, m, key,
                            store.taskWorkDir(task.getProjectId(), key), record.getRunId(),
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    store.saveTask(t);
                    store.saveUqRecord(fresh);
                } catch (IOException io) {
                    log.error("UQ状态写回失败", io);
                }
                emitLog(key, "UQ评估失败: " + e.getMessage());
            } finally {
                running.remove(key + ":uq");
                SseEmitter em = uqLogEmitters.remove(key);
                if (em != null) {
                    try { em.complete(); } catch (Exception ignore) { }
                }
            }
        });
        return record;
    }

    /**
     * UQ 交付 Excel:交付合同为 posterior_<method>.xlsx(Excel/子目录)及旧式 2p4_uq_method_*.xlsx,
     * 位置跨 {uq-output}/{runId}/Excel/ 等多层,故递归深度3按扩展名找最新。
     */
    /** F-07-TC27 更新后试车模型不确定性评估(Start_TC27_UQ_ModelAssessment_01;关联图F-07-TC27)。
     *  输入合同(sht_tc27_uq_input_contract):modelFile=本任务TC27交付(旁侧须有同名身份JSON)、
     *  upstreamModelFile=上游2p4参数化交付、steadyTrainingFile=稳态均值、trainingHistoryFile=试车历程;
     *  测试可选(testPointFiles/testHistoryFiles);方法限C/D。与TC24路径(F-07-TC24)互不相干。 */
    public EngineModels.UqRecord runTc27Uq(EngineModels.ModelingTask task, String method, String modelWorkbook, String modelAssetId) throws IOException {
        final String key = task.getId();
        if (!EngineModels.ModelingTask.ST_COMPLETED.equals(task.getStatus())) {
            throw new IOException("请先完成更新建模,再发起不确定性评估");
        }
        final String m = method == null ? "D" : method.trim().toUpperCase();
        if (!m.matches("[CD]")) {
            throw new IOException("更新后试车模型UQ方法仅支持C/D(TC27:UQ:Method)");
        }
        if (task.getUqStatus() != null && ("EXECUTING".equals(task.getUqStatus()) || "PREPARING".equals(task.getUqStatus()))) {
            throw new IOException("UQ评估正在执行中,不能重复发起");
        }
        if (modelWorkbook == null || modelWorkbook.trim().isEmpty()) {
            throw new IOException("未找到已登记的模型成果;请先在建模结果页登记到模型成果");
        }
        File modelFile = new File(modelWorkbook);
        if (!modelFile.isFile()) throw new IOException("模型交付Excel不存在: " + modelWorkbook);
        File sidecar = new File(modelFile.getParentFile(),
                modelFile.getName().replaceAll("\\.xlsx$", "_identity.json"));
        if (!sidecar.isFile()) {
            throw new IOException("模型交付缺少身份JSON(" + sidecar.getName() + ");"
                    + "旧版程序产物不含身份文件,请重新执行一次更新建模后再发起评估");
        }
        if (task.getUpstreamModelFile() == null || task.getUpstreamModelFile().trim().isEmpty()) {
            throw new IOException("缺少上游2p4参数化交付(upstreamModelFile)");
        }
        if (task.getTrainingFile() == null || task.getTrainingFile().trim().isEmpty()) {
            throw new IOException("缺少稳态训练均值Excel");
        }
        if (task.getHistoryFile() == null || task.getHistoryFile().trim().isEmpty()) {
            throw new IOException("缺少试车训练历程Excel");
        }
        final UqRecord record = new UqRecord();
        record.setProjectId(task.getProjectId());
        record.setTaskId(key);
        record.setMethod(m);
        record.setStatus(UqRecord.ST_EXECUTING);
        record.setMessage("准备TC27 UQ程序工作副本");
        String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
        record.setRunId("tc27_" + m.toLowerCase() + "_" + ts);
        record.setStartedAt(System.currentTimeMillis());
        store.saveUqRecord(record);

        task.setUqStatus("PREPARING");
        task.setUqMessage("准备TC27 UQ评估(合同与输入核对)");
        task.setUqRunId(record.getRunId());
        // 入口即落 uqStartedAt:避免首次/status轮询用旧时间戳误判"会话中断"(与 TC24/F3 同口径)
        task.setUqStartedAt(System.currentTimeMillis());
        store.saveTask(task);
        logBuffers.put(key, new ArrayList<>());
        uqCancelPending.remove(key + ":uq");
        emitLog(key, "发起TC27 UQ评估: method=" + m + ", runId=" + record.getRunId());

        final String modelFileF = modelFile.getAbsolutePath();
        final String upstream = task.getUpstreamModelFile();
        final String steadyTraining = task.getTrainingFile();
        final String historyTraining = task.getHistoryFile();
        final String testPoint = task.getTestFile();
        final String testHistory = task.getHistoryTestFile();
        executor.submit(() -> {
            ModelingTaskRunner runner = null;
            try {
                File programCopy = ensureTc24Source(task.getProjectId());
                File workDir = store.taskWorkDir(task.getProjectId(), key);
                File adapterDir = new File(workDir, "tc27-uq-work");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
                // TC27合同:非resume不允许复用已有运行的输出目录(local_preflight报"输出目录已有运行"),
                // 每次发起用带runId的全新批次目录
                File uqOutputDir = new File(workDir, "tc27-uq-output-" + record.getRunId());
                if (!uqOutputDir.exists() && !uqOutputDir.mkdirs()) throw new IOException("无法创建UQ输出目录");
                // 同一秒内重复发起会落到同一个批次目录:清掉上次残留的物理回放缓存，
                // 避免命中历史失败候选(缓存命中时不校验 valid，会把失败当结果复用)。
                int staleCache = purgePhysicsCache(new File(uqOutputDir, "MiddleData"), 3);
                if (staleCache > 0) {
                    emitLog(key, "已清理上次残留的物理回放缓存 " + staleCache + " 组，本次将重新求值");
                }
                writeTc27UqAdapter(adapterDir, programCopy);

                Map<String, Object> options = new LinkedHashMap<>();
                options.put("modelFile", abs(modelFileF));
                options.put("upstreamModelFile", abs(upstream));
                options.put("steadyTrainingFile", abs(steadyTraining));
                options.put("trainingHistoryFile", abs(historyTraining));
                options.put("outputDirectory", uqOutputDir.getAbsolutePath().replace('\\', '/'));
                if (testPoint != null && !testPoint.trim().isEmpty()) {
                    java.util.List<String> tp = new ArrayList<>();
                    tp.add(abs(testPoint));
                    options.put("testPointFiles", tp);
                }
                if (testHistory != null && !testHistory.trim().isEmpty()) {
                    java.util.List<String> th = new ArrayList<>();
                    th.add(abs(testHistory));
                    options.put("testHistoryFiles", th);
                }
                Map<String, Object> request = new LinkedHashMap<>();
                request.put("method", m);
                request.put("execute", true);
                request.put("options", options);
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("request", request);
                File resultFile = new File(adapterDir, "tc27-uq-result.json");
                call.put("resultFile", resultFile.getAbsolutePath().replace('\\', '/'));
                File configFile = new File(adapterDir, "tc27-uq-config.json");
                com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
                om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
                Files.write(configFile.toPath(), om.writeValueAsBytes(call));

                UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                fresh.setStatus(UqRecord.ST_EXECUTING);
                fresh.setMessage("TC27 UQ评估执行中(方法 " + m + ")");
                store.saveUqRecord(fresh);
                EngineModels.ModelingTask t = store.getTask(task.getProjectId(), key);
                t.setUqStatus("EXECUTING");
                t.setUqMessage("TC27 UQ评估执行中(方法 " + m + ")");
                t.setUqStartedAt(System.currentTimeMillis());
                store.saveTask(t);
                emitLog(key, "调用 Start_TC27_UQ_ModelAssessment_01, method=" + m);
                if (uqCancelPending.remove(key + ":uq") != null) {
                    throw new java.util.concurrent.CancellationException("已在准备阶段取消");
                }
                runner = modelingRunnerFactory.create(adapterDir, "dmg_tc27_uq_task",
                        new Object[]{configFile.getAbsolutePath()},
                        new File(workDir, "tc27-uq-run.log"), enginePool,
                        new MatlabFunctionRunner.ProgressCancellationSink() {
                            @Override public void onProgress(String message) { emitLog(key, message); }
                            @Override public boolean isCancellationRequested() { return false; }
                        });
                running.put(key + ":uq", runner);
                if (uqCancelPending.remove(key + ":uq") != null) {
                    runner.requestCancel();
                    throw new java.util.concurrent.CancellationException("已在启动阶段取消");
                }
                runner.run();
                // 适配器返回'ok',结果在resultFile里(F3同款收尾;prepPayload会把'ok'误当JSON解析)
                Map<String, Object> result = resultFile.exists()
                        ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(resultFile, Map.class)
                        : new LinkedHashMap<>();
                t = store.getTask(task.getProjectId(), key);
                t.setUqFinishedAt(System.currentTimeMillis());
                String status = result.get("status") != null
                        ? result.get("status").toString() : "failed";
                fresh = store.getUqRecord(record.getProjectId(), record.getId());
                fresh.setFinishedAt(System.currentTimeMillis());
                File delivery = findUqDeliveryExcelDeep(uqOutputDir);
                if ("failed".equals(status)) {
                    // 失败原因必须能从 status 接口直接读到，不能只留「详见日志」
                    applyUqFailure(t, fresh, m, key, uqOutputDir, record.getRunId(), "UQ程序返回失败");
                } else {
                    t.setUqStatus("COMPLETED");
                    t.setUqMessage("UQ评估完成;结果另存,不覆盖确定性估计值");
                    fresh.setStatus(UqRecord.ST_COMPLETED);
                    fresh.setMessage("UQ评估完成;结果另存,不覆盖确定性估计值");
                    fresh.setDeliveryFile(delivery != null ? delivery.getAbsolutePath() : null);
                }
                store.saveTask(t);
                store.saveUqRecord(fresh);
                if (modelAssetId != null && !modelAssetId.isEmpty() && delivery != null) {
                    linkUqToModel(task.getProjectId(), modelAssetId, fresh.getId());
                }
                if (fresh.getDeliveryFile() != null) {
                    try {
                        File detail2 = readExcelDetail(task.getProjectId(), new File(fresh.getDeliveryFile()),
                                new File(uqOutputDir, fresh.getRunId() + "_dmg_uq_detail.json"));
                        if (detail2 != null && detail2.exists()) {
                            fresh = store.getUqRecord(record.getProjectId(), record.getId());
                            fresh.setDetailFile(detail2.getAbsolutePath());
                            store.saveUqRecord(fresh);
                        }
                    } catch (Exception re) {
                        emitLog(key, "UQ结果明细生成失败(不影响评估结果): " + re.getMessage());
                    }
                }
                emitLog(key, "TC27 UQ评估结束: " + fresh.getStatus());
            } catch (java.util.concurrent.CancellationException ce) {
                log.info("TC27 UQ被用户取消: {}", key);
                try {
                    EngineModels.ModelingTask t = store.getTask(task.getProjectId(), key);
                    t.setUqStatus("FAILED");
                    t.setUqFinishedAt(System.currentTimeMillis());
                    t.setUqMessage("已手动取消评估;结果不保存,可重新发起");
                    store.saveTask(t);
                    UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                    fresh.setStatus(UqRecord.ST_FAILED);
                    fresh.setFinishedAt(System.currentTimeMillis());
                    fresh.setMessage("已手动取消评估");
                    store.saveUqRecord(fresh);
                } catch (IOException io) {
                    log.error("UQ取消状态写回失败", io);
                }
            } catch (Exception e) {
                log.error("TC27 UQ执行失败: {}", key, e);
                try {
                    EngineModels.ModelingTask t = store.getTask(task.getProjectId(), key);
                    t.setUqFinishedAt(System.currentTimeMillis());
                    UqRecord fresh = store.getUqRecord(record.getProjectId(), record.getId());
                    fresh.setFinishedAt(System.currentTimeMillis());
                    applyUqFailure(t, fresh, m, key,
                            store.taskWorkDir(task.getProjectId(), key), record.getRunId(),
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    store.saveTask(t);
                    store.saveUqRecord(fresh);
                } catch (IOException io) {
                    log.error("UQ失败状态写回失败", io);
                }
                emitLog(key, "UQ评估失败: " + e.getMessage());
            } finally {
                running.remove(key + ":uq");
            }
        });
        return record;
    }

    /**
     * 出错绕路:执行 UQ runner,若报 GTESS.dll/thunk 加载失败(异常或结果/日志三类信号),
     * 则用 Java 绝对路径预加载依赖 DLL 后重试一次。正常路径优先,只在真报错后绕;
     * 不改 MATLAB 源码、不要求生产机装 VC++/UCRT。
     */
    private Object invokeUqWithDllDetour(ModelingTaskRunner runner, File adapterDir, File configFile,
                                         File workDir, File programCopy, String key, String tag) throws Exception {
        File resultFile = new File(adapterDir, "uq-result.json");
        Object result;
        try {
            result = prepPayload(runner.run(), resultFile);
        } catch (Exception first) {
            if (!NativeDllDetour.isDllThunkFailure(first.getMessage())
                    && !NativeDllDetour.isDllThunkFailure(uqLogTailText(key))) {
                throw first;
            }
            log.warn("TC24 UQ {} 检测到GTESS/thunk失败(异常),尝试Java预加载DLL绕路: task={}", tag, key, first);
            result = retryUqAfterDllPreload(adapterDir, configFile, workDir, programCopy, key, tag);
        }
        if (isThunkFailure(result, key)) {
            log.warn("TC24 UQ {} 检测到GTESS/thunk失败(结果/日志),尝试Java预加载DLL绕路: task={}", tag, key);
            Object retried = retryUqAfterDllPreload(adapterDir, configFile, workDir, programCopy, key, tag);
            if (retried != null) result = retried;
        }
        return result;
    }

    /** Java 侧预加载 DLL 后用新 runner 重跑一次;预加载失败返回 null,沿用原失败。 */
    private Object retryUqAfterDllPreload(File adapterDir, File configFile, File workDir,
                                          File programCopy, String key, String tag) throws Exception {
        if (!NativeDllDetour.preload(adapterDir, workDir, programCopy)) {
            emitLog(key, "环境绕路失败:未在交付目录找到可加载的 GTESS.dll,保留原始错误");
            return null;
        }
        emitLog(key, "环境绕路:GTESS.dll/thunk加载失败,已用Java预加载依赖DLL后重试一次");
        logBuffers.put(key, new ArrayList<>());
        ModelingTaskRunner r2 = modelingRunnerFactory.create(adapterDir, "dmg_tc24_task",
                new Object[]{configFile.getAbsolutePath()},
                new File(workDir, "uq-run.log"), enginePool,
                new MatlabFunctionRunner.ProgressCancellationSink() {
                    @Override public void onProgress(String message) { emitLog(key, message); }
                    @Override public boolean isCancellationRequested() { return false; }
                });
        running.put(key + ":uq", r2);
        return prepPayload(r2.run(), new File(adapterDir, "uq-result.json"));
    }

    /** 结果 JSON 或最近日志里是否出现 GTESS/thunk 加载失败信号。 */
    private boolean isThunkFailure(Object result, String key) {
        if (result != null) {
            String text = String.valueOf(result);
            if (NativeDllDetour.isDllThunkFailure(text)) return true;
        }
        return NativeDllDetour.isDllThunkFailure(uqLogTailText(key));
    }

    /** 取最近若干行 UQ 日志拼接(判定 DLL 失败用,控制长度)。 */
    private String uqLogTailText(String key) {
        List<String> lines = logBuffers.get(key);
        if (lines == null || lines.isEmpty()) return "";
        int from = Math.max(0, lines.size() - 60);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
        return sb.toString();
    }

    /**
     * UQ 失败统一收尾：把日志还原成结构化诊断，写进 uqMessage 与 uqResult.diagnostics，
     * 并把完整日志落盘为报告文件。
     *
     * <p>生产环境常常无法登录服务器看日志，只能调 status 接口；因此失败原因(阶段、气热平衡四项、
     * 越界工况坐标、候选统计)必须直接体现在 uqMessage 里，而不是只留一句「详见日志」。
     */
    private void applyUqFailure(EngineModels.ModelingTask task, UqRecord record, String method,
                                String key, File workDir, String prefix, String fallbackMessage) {
        Map<String, Object> diag;
        try {
            List<String> lines = new ArrayList<>(logBuffers.getOrDefault(key, java.util.Collections.emptyList()));
            diag = UqDiagnostics.analyze(task.getKind(), method, lines);
            // 点级失败消息本身不含 point_id，用工况坐标在本次运行的稳态均值表里反查
            List<Map<String, Object>> suspected = UqPointLocator.locate(workDir,
                    diag.get("outOfRange") instanceof List ? (List<?>) diag.get("outOfRange") : null);
            if (!suspected.isEmpty()) {
                diag.put("suspectedPoints", suspected);
            }
            File report = UqDiagnostics.writeReport(workDir, prefix, diag, lines);
            if (report != null) {
                diag.put("reportFile", report.getAbsolutePath());
            }
        } catch (Exception e) {
            // 诊断本身失败不能影响失败状态与原始报错写回
            log.warn("UQ诊断生成失败(不影响失败状态写回): {}", e.toString());
            diag = new LinkedHashMap<>();
            diag.put("failureClass", "unknown");
            diag.put("stage", "未识别阶段");
        }
        String text = UqDiagnostics.summaryText(diag);
        if ("unknown".equals(String.valueOf(diag.get("failureClass")))
                && fallbackMessage != null && !fallbackMessage.isEmpty()) {
            text = "UQ评估失败：" + MojibakeUtil.repair(fallbackMessage) + "\n" + text;
        }
        task.setUqStatus("FAILED");
        Map<String, Object> res = task.getUqResult();
        if (res == null) {
            res = new LinkedHashMap<>();
            task.setUqResult(res);
        }
        res.put("diagnostics", diag);
        task.setUqMessage(text);
        if (record != null) {
            record.setStatus(UqRecord.ST_FAILED);
            record.setMessage(text);
        }
    }

    /** 删除输出目录下的物理回放缓存(uq_replay_*)，让下次评估重新求值而不是命中历史失败候选。 */
    private int purgePhysicsCache(File root, int maxDepth) {
        if (root == null || !root.isDirectory()) {
            return 0;
        }
        int removed = 0;
        File[] kids = root.listFiles();
        if (kids == null) {
            return 0;
        }
        for (File f : kids) {
            if (!f.isDirectory()) {
                continue;
            }
            if (f.getName().startsWith("uq_replay_")) {
                try {
                    deleteRecursively(f);
                    removed++;
                } catch (IOException ignore) {
                    log.warn("物理回放缓存清理失败(不影响本次评估): {}", f.getAbsolutePath());
                }
            } else if (maxDepth > 1) {
                removed += purgePhysicsCache(f, maxDepth - 1);
            }
        }
        return removed;
    }

    /** dmg_tc27_uq_task.m(ASCII-only):透传Start_TC27_UQ_ModelAssessment_01并回写JSON结果。 */
    private synchronized void writeTc27UqAdapter(File adapterDir, File programCopy) throws IOException {
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_tc27_uq_task(configFile)\n");
        m.append("% F-07-TC27 UQ adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
        m.append("rehash;\n");
        m.append("r = Start_TC27_UQ_ModelAssessment_01(c.request);\n");
        m.append("payload = jsonencode(dmg_jsonable(r));\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(matlabJsonableFn());
        Files.write(new File(adapterDir, "dmg_tc27_uq_task.m").toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    /** TC27 UQ交付扫描:交付Excel可能落在report_outputs等较深目录,走6层取最新。 */
    /** dmg_tc27_read.m:TC27 UQ交付的参数区间表(ParameterDictionary逐参数 + PosteriorSamples加权分位数)。 */
    private boolean runTc27ReadAdapter(String resultFile, File detailOut, String projectId,
                                       StringBuilder errorOut) throws IOException {
        // schema自检:旧版明细(无posteriorQ025字段)视为无效,按新schema重新生成
        if (detailOut.exists()) {
            try {
                String prev = com.tsinghua.matlab.MatlabCharset.read(detailOut.toPath());
                if (prev.contains("posteriorQ025")) return true;
            } catch (Exception ignore) { }
        }
        if (modelingRunnerFactory.cppActive()) {
            String msg = "engine.mode=cpp 不支持 MATLAB 回读适配器 dmg_tc27_read;"
                    + "TC27交付应由 Java POI 直读(Tc27DeliveryDetailReader),POI 失败时无 MATLAB 兜底";
            if (errorOut != null) errorOut.append(msg);
            throw new IOException(msg);
        }
        try {
            File programCopy = ensureTc24Source(projectId);
            File adapterDir = new File(System.getProperty("java.io.tmpdir"), "datamodelgov-read-adapter");
            if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建回读适配器目录");
            StringBuilder m = new StringBuilder();
            m.append("function r = dmg_tc27_read(configFile)\n");
            m.append("c = jsondecode(fileread(configFile));\n");
            m.append("addpath('" + programCopy.getAbsolutePath().replace(File.separatorChar, '/') + "', '-begin');\n");
            m.append("rehash;\n");
            m.append("file = c.resultFile;\n");
            m.append("t=readtable(file,'Sheet','ParameterDictionary','PreserveVariableNames',true);\n");
            m.append("s=readtable(file,'Sheet','PosteriorSamples','PreserveVariableNames',true);\n");
            m.append("man=readtable(file,'Sheet','Manifest','PreserveVariableNames',true);\n");
            m.append("w=s.weight(:); w=w/max(sum(w));\n");
            m.append("n=height(t); names=cellstr(string(t.node_id)); gk=cellstr(string(t.group_kind));\n");
            m.append("pm=zeros(n,1);pmed=zeros(n,1);q025=zeros(n,1);q975=zeros(n,1);cw=zeros(n,1);\n");
            m.append("for j=1:n\n");
            m.append("    th=s.(names{j}); [th,ord]=sort(th); ww=w(ord); cs=cumsum(ww); cs=cs/max(cs);\n");
            m.append("    pm(j)=sum(th.*w);\n");
            m.append("    pmed(j)=th(find(cs>=0.50,1));\n");
            m.append("    lo=th(find(cs>=0.025,1)); hi=th(find(cs>=0.975,1)); q025(j)=lo; q975(j)=hi; cw(j)=hi-lo;\n");
            m.append("end\n");
            m.append("base=cell(n,1);\n");
            m.append("for j=1:n\n");
            m.append("    parts=strsplit(names{j},'_');\n");
            m.append("    if numel(parts)>1, base{j}=strjoin(parts(1:end-1),'_'); else, base{j}=names{j}; end\n");
            m.append("end\n");
            m.append("T=table(names,base,gk,double(t.c_index),double(t.coordinate),double(t.point_estimate),double(t.lower_bound),double(t.upper_bound),pm,pmed,q025,q975,cw, ...\n");
            m.append("    'VariableNames',{'name','baseName','groupKind','c_index','coordinate','deterministicEstimate','lower_bound','upper_bound','posteriorMean','posteriorMedian','posteriorQ025','posteriorQ975','credibleWidth95'});\n");
            m.append("mf=struct();\n");
            m.append("fns=man.Properties.VariableNames;\n");
            m.append("for k=1:numel(fns)\n");
            m.append("    col=man.(fns{k});\n");
            m.append("    if numel(col)>=1 && iscell(col), mf.(fns{k})=char(string(col{1,1})); elseif numel(col)>=1, mf.(fns{k})=char(string(col(1,1))); end\n");
            m.append("end\n");
            m.append("view=struct('parameterTable',table2struct(T),'delivery',struct('manifest',mf));\n");
            m.append("payload=jsonencode(view);\n");
            m.append("fid=fopen(c.detailFile,'w','n','UTF-8'); fwrite(fid,payload,'char'); fclose(fid);\n");
            m.append("r='ok';\n");
            m.append("end\n");
            Files.write(new File(adapterDir, "dmg_tc27_read.m").toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("resultFile", resultFile.replace(File.separatorChar, '/'));
            cfg.put("detailFile", detailOut.getAbsolutePath().replace(File.separatorChar, '/'));
            File configFile = new File(adapterDir, "tc27-read-config.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(configFile.toPath(), om.writeValueAsBytes(cfg));
            ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc27_read",
                    new Object[]{configFile.getAbsolutePath()},
                    new File(adapterDir, "tc27-read.log"), enginePool,
                    new MatlabFunctionRunner.ProgressCancellationSink() {
                        @Override public void onProgress(String message) { }
                        @Override public boolean isCancellationRequested() { return false; }
                    });
            runner.run();
            return detailOut.exists();
        } catch (Exception e) {
            if (errorOut != null) {
                errorOut.append(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            log.warn("TC27结果明细回读失败: {}", resultFile, e);
            return false;
        }
    }

    private File findUqDeliveryExcelDeep(File uqOutputDir) {
        if (!uqOutputDir.isDirectory()) return null; // 目录不存在直接返回,避免Files.walk抛NoSuchFileException
        try (Stream<Path> walk = Files.walk(uqOutputDir.toPath(), 6)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            log.warn("扫描TC27 UQ交付目录失败: {}", uqOutputDir, e);
            return null;
        }
    }

    private File findUqDeliveryExcel(File uqOutputDir, String runId) {
        if (!uqOutputDir.isDirectory()) return null; // 目录不存在直接返回,避免Files.walk抛NoSuchFileException
        try (Stream<Path> walk = Files.walk(uqOutputDir.toPath(), 3)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            log.warn("扫描UQ交付目录失败: {}", uqOutputDir, e);
            return null;
        }
    }


    /** 为UQ记录定位交付Excel:记录字段优先,缺失时从任务result摘要的delivery.workbookFile回补,
     *  再按 UQ runId 匹配任务目录下的专用输出目录(自演化 evolution-uq-<runId> / 飞参 f3-*-uq-<runId>),
     *  最后回退 TC24 固定的 uq-output;所有目录不存在时如实返回 null,不抛 NoSuchFileException。 */
    public File findUqDeliveryForRecord(String projectId, EngineModels.UqRecord record) throws IOException {
        if (record.getDeliveryFile() != null && new File(record.getDeliveryFile()).isFile()) {
            return new File(record.getDeliveryFile());
        }
        EngineModels.ModelingTask task = store.getTask(projectId, record.getTaskId());
        if (task != null && task.getUqResult() != null) {
            // TC24 UQ 写 delivery.workbookFile;F3/自演化 UQ 的 uqResult 直接带 workbook/deliveryFile
            for (String[] path : new String[][]{{"delivery", "workbookFile"}, {"workbook", null}, {"deliveryFile", null}}) {
                Object cur = task.getUqResult().get(path[0]);
                if (path[1] != null && cur instanceof Map) cur = ((Map<?, ?>) cur).get(path[1]);
                if (cur != null && new File(String.valueOf(cur)).isFile()) {
                    record.setDeliveryFile(String.valueOf(cur));
                    store.saveUqRecord(record);
                    return new File(String.valueOf(cur));
                }
            }
        }
        File dir = store.taskWorkDir(projectId, record.getTaskId());
        // 兜底:任务目录下按 UQ runId 匹配专用输出目录(目录名以 -<runId> 结尾)
        String rid = record.getRunId() == null ? "" : record.getRunId().trim();
        if (!rid.isEmpty() && dir.isDirectory()) {
            File[] candDirs = dir.listFiles((d, n) -> n.endsWith("-" + rid));
            File best = null;
            if (candDirs != null) {
                for (File c : candDirs) {
                    File hit = findUqDeliveryExcelDeep(c);
                    if (hit != null && (best == null || hit.lastModified() > best.lastModified())) best = hit;
                }
            }
            if (best != null) return best;
        }
        // TC24 固定目录(不存在时不再 Files.walk 抛 NoSuchFileException)
        File uqOut = new File(dir, "uq-output");
        if (uqOut.isDirectory()) {
            File hit = findUqDeliveryExcel(uqOut, record.getRunId());
            if (hit != null) return hit;
        }
        // 最后兜底:按 UQ 交付文件名特征在任务目录内深扫——历史记录因 uqConfig 未展开,
        // C++ f3_uq 曾把交付写到适配器目录等非标准位置;限定 uq/posterior 交付名避免误命中训练数据
        if (dir.isDirectory()) {
            try (Stream<Path> walk = Files.walk(dir.toPath(), 5)) {
                File hit = walk.map(Path::toFile)
                        .filter(f -> {
                            String n = f.getName().toLowerCase();
                            return f.isFile() && n.endsWith(".xlsx")
                                    && (n.contains("uq") || n.startsWith("posterior_"));
                        })
                        .max(Comparator.comparingLong(File::lastModified))
                        .orElse(null);
                if (hit != null) return hit;
            } catch (IOException e) {
                log.warn("UQ交付深扫失败: {}", dir, e);
            }
        }
        return null;
    }

    /** 把 UQ 记录 id 追加到模型成果的 uqRecordIds(去重)。 */
    private void linkUqToModel(String projectId, String modelAssetId, String uqRecordId) {
        try {
            for (EngineModels.ModelAsset a : store.listModels(projectId)) {
                if (modelAssetId.equals(a.getId())) {
                    if (a.getUqRecordIds() == null) a.setUqRecordIds(new ArrayList<>());
                    if (!a.getUqRecordIds().contains(uqRecordId)) a.getUqRecordIds().add(uqRecordId);
                    store.saveModel(a);
                    return;
                }
            }
        } catch (Exception e) {
            log.warn("UQ记录关联模型失败: {} -> {}", uqRecordId, modelAssetId, e);
        }
    }

    private String projectId0(String pid) { return pid; }

    /* ---------- TC27 稳态试车更新(kind=steady_update,F-02) ---------- */

    /**
     * TC27准备:Start_TC27_SteadyModelUpdate_01(preview=true,execute=false)只跑05数据准备,
     * 在tc27目录形成preview identity;配置并执行更新(execute=true)在同一目录复用05结果跑06。
     */
    public EngineModels.ModelingTask startTc27Prepare(EngineModels.ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        task.setStatus(EngineModels.ModelingTask.ST_PREPARING);
        task.setStartedAt(System.currentTimeMillis()); // 准备也是一次执行动作:否则完成回READY后会被判为空闲草稿,运行记录行被清理
        task.setPrepMessage(null); // 清掉上一次结果,避免运行中被误判为已准备完成
        task.setMessage("TC27数据准备中(05:原工况均值+新窗口+小幅段)");
        store.saveTask(task);
        logBuffers.put(key, new ArrayList<>());
        emitLog(key, "发起TC27数据准备: route=" + task.getRoute() + ", method=" + task.getUpdateMethod()
                + ", upstream=" + fileName0(task.getUpstreamModelFile()));
        executor.submit(() -> tc27Exec(task, "prepare"));
        return task;
    }

    /** TC27执行更新(execute=true,复用preview):06辨识后交付更新模型Excel。 */
    public EngineModels.ModelingTask startTc27Run(EngineModels.ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        task.setStatus(EngineModels.ModelingTask.ST_RUNNING);
        task.setMessage("TC27模型更新执行中(06稳态调度辨识)");
        task.setStartedAt(System.currentTimeMillis());
        store.saveTask(task);
        logBuffers.putIfAbsent(key, new ArrayList<>());
        emitLog(key, "发起TC27模型更新: method=" + task.getUpdateMethod());
        executor.submit(() -> tc27Exec(task, "run"));
        return task;
    }

    private void tc27Exec(EngineModels.ModelingTask task, String action) {
        final String key = task.getId();
        boolean isPrepare = "prepare".equals(action);
        try {
            File programCopy = ensureTc24Source(task.getProjectId());
            File workDir = store.taskWorkDir(task.getProjectId(), task.getId());
            // 合同目录 tc27 由程序自行创建(preview 断言目录必须不存在);适配器放 tc27-work 临时区
            File outDir = new File(workDir, "tc27");
            File adapterDir = new File(workDir, "tc27-work");
            if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建TC27适配器目录");
            writeTc27Adapter(adapterDir, programCopy);

            Map<String, Object> request = new LinkedHashMap<>();
            request.put("upstreamModelFile", task.getUpstreamModelFile().replace('\\', '/'));
            request.put("steadyTrainingFile", task.getTrainingFile().replace('\\', '/'));
            request.put("trainingHistoryFile", task.getHistoryFile().replace('\\', '/'));
            request.put("testPointFiles", task.getTestFile() != null
                    ? new ArrayList<>(java.util.Collections.singletonList(
                            task.getTestFile().replace('\\', '/'))) : new ArrayList<>());
            request.put("testHistoryFiles", task.getHistoryTestFile() != null
                    ? new ArrayList<>(java.util.Collections.singletonList(
                            task.getHistoryTestFile().replace('\\', '/'))) : new ArrayList<>());
            request.put("route", task.getRoute() == null ? "steady" : task.getRoute());
            request.put("method", task.getUpdateMethod() == null ? "II" : task.getUpdateMethod());
            request.put("includeSmallHistory", Boolean.TRUE.equals(task.getIncludeSmallHistory()));
            request.put("plot", false);
            request.put("runTag", task.getRunId() == null ? "WB01" : task.getRunId());
            request.put("outputDirectory", outDir.getAbsolutePath().replace('\\', '/'));
            if (isPrepare) {
                request.put("preview", true);
                request.put("execute", false);
            } else {
                request.put("preview", false);
                request.put("execute", true);
            }

            Map<String, Object> call = new LinkedHashMap<>();
            call.put("action", action);
            call.put("outputDir", outDir.getAbsolutePath().replace('\\', '/'));
            call.put("request", request);
            // 重新执行:清掉上次失败/中断遗留的run_control状态(open会断言"运行已存在"),
            // 05预览(MiddleData)保留可复用;本次执行以全新run身份开始
            if (!isPrepare) {
                File runControl = new File(outDir, "run_control");
                if (runControl.exists()) {
                    deleteRecursively(runControl);
                    emitLog(key, "已清理上次运行残留的run_control;本次为全新执行");
                }
            }
            File resultFile = new File(adapterDir, "tc27-" + action + "-result.json");
            call.put("resultFile", resultFile.getAbsolutePath().replace('\\', '/'));
            File cf = new File(adapterDir, "tc27-" + action + "-config.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(cf.toPath(), om.writeValueAsBytes(call));

            emitLog(key, isPrepare ? "调用 Start_TC27_SteadyModelUpdate_01(preview): 只跑05数据准备"
                    : "调用 Start_TC27_SteadyModelUpdate_01(execute): 06稳态调度辨识");
            ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc27_task",
                    new Object[]{cf.getAbsolutePath()},
                    new File(workDir, "tc27-" + action + ".log"), enginePool,
                    new MatlabFunctionRunner.ProgressCancellationSink() {
                        @Override public void onProgress(String message) { emitLog(key, message); }
                        @Override public boolean isCancellationRequested() { return false; }
                    });
            running.put(key + ":tc27", runner);
            runner.run();

            Map<String, Object> result = resultFile.exists()
                    ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(resultFile, Map.class)
                    : new LinkedHashMap<>();
            EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
            if (t == null) return;
            if (isPrepare) {
                t.setStatus(EngineModels.ModelingTask.ST_READY);
                t.setPrepMessage(summarizeTc27Prepared(result));
                t.setMessage("数据准备完成;可配置并执行更新");
                stashPrepEstimate(t, result);
                emitLog(key, "TC27数据准备完成");
            } else {
                File delivery = findTc27Delivery(outDir);
                t.setStatus(EngineModels.ModelingTask.ST_COMPLETED);
                t.setFinishedAt(System.currentTimeMillis());
                t.setMessage(delivery != null ? "更新完成;更新模型已交付,可登记到模型成果"
                        : "更新完成;未找到交付Excel,请检查tc27输出");
                t.setErrorKind(null);
                Map<String, Object> sum = new LinkedHashMap<>();
                sum.put("runId", result.getOrDefault("runId", ""));
                sum.put("route", result.getOrDefault("route", t.getRoute()));
                sum.put("method", result.getOrDefault("method", t.getUpdateMethod()));
                sum.put("upstreamRunId", result.getOrDefault("upstreamRunId", ""));
                sum.put("outputDirectory", outDir.getAbsolutePath());
                if (delivery != null) sum.put("deliveryWorkbookFile", delivery.getAbsolutePath());
                t.setResult(sum);
                emitLog(key, "TC27模型更新完成" + (delivery != null ? ": " + delivery.getName() : "(无交付Excel)"));
            }
            store.saveTask(t);
        } catch (Exception e) {
            log.error("TC27 {} 执行失败: {}", action, key, e);
            try {
                EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                if (t != null) {
                    t.setStatus(isPrepare ? EngineModels.ModelingTask.ST_READY : EngineModels.ModelingTask.ST_FAILED);
                    String rawMsg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    String msgTail = matlabErrorTail(new File(store.taskWorkDir(task.getProjectId(), task.getId()),
                            "tc27-" + action + ".log"));
                    String fullMsg = (isPrepare ? "TC27数据准备失败: " : "TC27模型更新失败: ") + rawMsg
                            + (msgTail.isEmpty() ? "" : "\nMATLAB错误定位:\n" + msgTail);
                    if (!isPrepare) {
                        t.setFinishedAt(System.currentTimeMillis());
                        t.setErrorKind(MatlabErrorDiagnostics.classify(fullMsg, EngineModels.ModelingTask.ERR_NUMERIC));
                    }
                    t.setMessage(MatlabErrorDiagnostics.decorate(fullMsg));
                    store.saveTask(t);
                }
            } catch (IOException io) {
                log.error("TC27状态写回失败", io);
            }
            emitLog(key, "TC27 " + action + " 失败: " + e.getMessage());
        } finally {
            running.remove(key + ":tc27");
        }
    }

    /** 05准备摘要(展示"数据处理结果"行);程序result缺字段时回退通用描述。 */
    /** 05准备摘要(图01-17): 准备完成：N个训练点，G组，S段小幅历程。+ 身份行 + 预计用时行。 */
    /** 从MATLAB运行日志中提取错误堆栈尾部(stderr段);过滤 readtable 警告,只留真实原因。 */
    private String matlabErrorTail(File logFile) {
        try {
            if (!logFile.isFile()) return "";
            return MatlabErrorDiagnostics.cleanLogTail(
                    Files.readAllLines(logFile.toPath()), 16, 1500);
        } catch (Exception e) {
            return "";
        }
    }

    private String summarizeTc27Prepared(Map<String, Object> result) {
        if (result == null || result.isEmpty()) return "数据准备完成(摘要未返回,详见日志)";
        Map<String, Object> est = asMap(result.get("estimatedTime"));
        Map<String, Object> wl = est == null ? null : asMap(est.get("workload"));
        StringBuilder sb = new StringBuilder("准备完成");
        if (wl != null) {
            sb.append("：").append(numStr(wl.get("trainingPoints"))).append("个训练点(原工况+新窗口均值)");
            sb.append("，").append(numStr(wl.get("groupCount"))).append("组");
            long small = numOrZero(wl.get("smallCount"));
            if (small > 0) sb.append("，").append(small).append("段小幅历程");
            long tp = numOrZero(wl.get("testPoints"));
            if (tp > 0) sb.append("；独立测试").append(tp).append("点");
            else sb.append("；两套测试均未提供");
        }
        sb.append("。");
        Object rid = result.get("runId");
        if (rid != null) sb.append("\n").append(rid).append(" · 预览身份随输出目录保存;可复用本次05结果执行更新。");
        if (est != null) {
            Double c = asDouble(est.get("center_s") != null ? est.get("center_s") : est.get("seconds"));
            Double lo = asDouble(est.get("lower_s") != null ? est.get("lower_s") : est.get("lowerSeconds"));
            Double up = asDouble(est.get("upper_s") != null ? est.get("upper_s") : est.get("upperSeconds"));
            if (c != null && c > 0) {
                sb.append("\n预计用时约").append(fmtMinutes(c));
                if (lo != null && up != null && lo > 0 && up > 0) {
                    sb.append("(参考范围").append(fmtMinutes(lo)).append(" ~ ").append(fmtMinutes(up)).append(")");
                }
                sb.append(";工程范围、非概率置信区间;按当前工作量缩放,以实际求解为准。");
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    /** 把估时/工作量摘要扁平化进任务result(前端预计用时卡片用)。 */
    private void stashPrepEstimate(EngineModels.ModelingTask t, Map<String, Object> result) {
        try {
            Map<String, Object> est = asMap(result.get("estimatedTime"));
            if (est == null) return;
            Map<String, Object> wl = asMap(est.get("workload"));
            Map<String, Object> prep = new LinkedHashMap<>();
            prep.put("center_s", asDouble(est.get("center_s") != null ? est.get("center_s") : est.get("seconds")));
            prep.put("lower_s", asDouble(est.get("lower_s") != null ? est.get("lower_s") : est.get("lowerSeconds")));
            prep.put("upper_s", asDouble(est.get("upper_s") != null ? est.get("upper_s") : est.get("upperSeconds")));
            if (wl != null) {
                prep.put("trainingPoints", numOrZero(wl.get("trainingPoints")));
                prep.put("groupCount", numOrZero(wl.get("groupCount")));
                prep.put("smallCount", numOrZero(wl.get("smallCount")));
                prep.put("testPoints", numOrZero(wl.get("testPoints")));
                prep.put("parameterCount", numOrZero(wl.get("parameterCount")));
            }
            Object basis = est.get("basis");
            if (basis != null) prep.put("basis", String.valueOf(basis));
            t.getResult().put("prepEstimate", prep);
        } catch (Exception e) {
            log.debug("估时摘要提取失败", e);
        }
    }

    private String numStr(Object o) {
        Double d = asDouble(o);
        return d == null ? "—" : (d == Math.floor(d) ? String.valueOf(d.longValue()) : String.valueOf(d));
    }

    private long numOrZero(Object o) {
        Double d = asDouble(o);
        return d == null ? 0 : Math.round(d);
    }

    private Double asDouble(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o != null) {
            try { return Double.parseDouble(String.valueOf(o)); } catch (NumberFormatException ignore) { }
        }
        return null;
    }

    private String fmtMinutes(double seconds) {
        double m = seconds / 60.0;
        return m >= 10 ? String.valueOf(Math.round(m)) + "分钟" : String.format("%.1f分钟", m);
    }

    /** TC27交付Excel:更新模型工作簿,在tc27目录深度2内找最新.xlsx。 */
    private File findTc27Delivery(File outDir) {
        File best = null;
        try (Stream<Path> walk = Files.walk(outDir.toPath(), 2)) {
            best = walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            log.warn("扫描TC27交付目录失败: {}", outDir, e);
        }
        return best;
    }

    /* ---------- TC27瞬态更新(kind=transient_update,F-03) ---------- */

    /** TC27瞬态交付Excel:outputDirectory深度3内最新xlsx。 */
    private File findTc27TransientDelivery(File outDir) {
        try (Stream<Path> walk = Files.walk(outDir.toPath(), 3)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            log.warn("扫描TC27瞬态交付目录失败: {}", outDir, e);
            return null;
        }
    }

    /** 训练拟合曲线CSV(training_fit*.csv),深度4内最新。 */
    private File findTc27TrainingFit(File outDir) {
        try (Stream<Path> walk = Files.walk(outDir.toPath(), 4)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().contains("training_fit"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** TC27瞬态准备:Start_TC27_TransientModelUpdate_01(preview=true)事件选段+05准备;outputDirectory由程序自建。 */
    public EngineModels.ModelingTask startTc27TransientPrepare(EngineModels.ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        task.setStatus(EngineModels.ModelingTask.ST_PREPARING);
        task.setStartedAt(System.currentTimeMillis()); // 同稳态准备:避免完成回READY后运行记录行被清理
        task.setPrepMessage(null); // 清掉上一次结果,避免运行中被误判为已准备完成
        task.setMessage("TC27瞬态数据准备中(事件选段+05)");
        store.saveTask(task);
        logBuffers.put(key, new ArrayList<>());
        emitLog(key, "发起TC27瞬态数据准备: upstream=" + fileName0(task.getTransientUpstreamFile()));
        executor.submit(() -> tc27TransientExec(task, "prepare"));
        return task;
    }

    /** TC27瞬态执行(execute=true):复用preview跑07瞬态辨识,交付组合瞬态模型。 */
    public EngineModels.ModelingTask startTc27TransientRun(EngineModels.ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        task.setStatus(EngineModels.ModelingTask.ST_RUNNING);
        task.setMessage("TC27瞬态辨识执行中(07)");
        task.setStartedAt(System.currentTimeMillis());
        store.saveTask(task);
        logBuffers.putIfAbsent(key, new ArrayList<>());
        emitLog(key, "发起TC27瞬态辨识执行");
        executor.submit(() -> tc27TransientExec(task, "run"));
        return task;
    }

    private void tc27TransientExec(EngineModels.ModelingTask task, String action) {
        final String key = task.getId();
        boolean isPrepare = "prepare".equals(action);
        try {
            File programCopy = ensureTc24Source(task.getProjectId());
            File workDir = store.taskWorkDir(task.getProjectId(), task.getId());
            File workTmp = new File(workDir, "tc27t-work");
            if (!workTmp.exists() && !workTmp.mkdirs()) throw new IOException("无法创建TC27瞬态适配器目录");
            File adapterDir = workTmp;
            File outDir = new File(workDir, "tc27-transient");
            writeTc27TransientAdapter(adapterDir, programCopy);

            Map<String, Object> request = new LinkedHashMap<>();
            request.put("steadyModelFile", task.getTransientUpstreamFile().replace('\\', '/'));
            request.put("trainingHistoryFile", task.getHistoryFile().replace('\\', '/'));
            request.put("testHistoryFiles", task.getHistoryTestFile() != null
                    ? java.util.Collections.singletonList(task.getHistoryTestFile().replace('\\', '/'))
                    : new ArrayList<>());
            request.put("selectionMode", task.getSelectionMode() == null ? "automatic" : task.getSelectionMode());
            if (task.getEventRangesS() != null && !task.getEventRangesS().isEmpty()) {
                List<List<Double>> ranges = new ArrayList<>();
                for (Double[] pair : task.getEventRangesS()) {
                    ranges.add(java.util.Arrays.asList(pair[0], pair[1]));
                }
                request.put("eventRanges_s", ranges);
            }
            request.put("runTag", task.getRunId() == null ? "WB_T01" : task.getRunId());
            if (task.getEstimationOptions() != null && !task.getEstimationOptions().isEmpty()) {
                request.put("estimationOptions", task.getEstimationOptions());
            }
            request.put("outputDirectory", outDir.getAbsolutePath().replace('\\', '/'));
            if (isPrepare) {
                request.put("preview", true);
                request.put("execute", false);
            } else {
                request.put("preview", false);
                request.put("execute", true);
            }

            Map<String, Object> call = new LinkedHashMap<>();
            call.put("action", action);
            call.put("outputDir", outDir.getAbsolutePath().replace('\\', '/'));
            call.put("request", request);
            File resultFile = new File(adapterDir, "tc27t-" + action + "-result.json");
            call.put("resultFile", resultFile.getAbsolutePath().replace('\\', '/'));
            File cf = new File(adapterDir, "tc27t-" + action + "-config.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(cf.toPath(), om.writeValueAsBytes(call));

            emitLog(key, isPrepare ? "调用 Start_TC27_TransientModelUpdate_01(preview)"
                    : "调用 Start_TC27_TransientModelUpdate_01(execute)");
            ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc27_transient_task",
                    new Object[]{cf.getAbsolutePath()},
                    new File(workDir, "tc27t-" + action + ".log"), enginePool,
                    new MatlabFunctionRunner.ProgressCancellationSink() {
                        @Override public void onProgress(String message) { emitLog(key, message); }
                        @Override public boolean isCancellationRequested() { return false; }
                    });
            running.put(key + ":tc27t", runner);
            runner.run();

            Map<String, Object> result = resultFile.exists()
                    ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(resultFile, Map.class)
                    : new LinkedHashMap<>();
            EngineModels.ModelingTask tk = store.getTask(task.getProjectId(), task.getId());
            if (tk == null) return;
            if (isPrepare) {
                tk.setStatus(EngineModels.ModelingTask.ST_READY);
                tk.setPrepMessage(summarizeTc27Prepared(result));
                tk.setMessage("瞬态数据准备完成;可配置并执行更新");
                emitLog(key, "TC27瞬态数据准备完成");
            } else {
                File delivery = findTc27TransientDelivery(outDir);
                tk.setStatus(delivery != null ? EngineModels.ModelingTask.ST_COMPLETED : EngineModels.ModelingTask.ST_FAILED);
                tk.setFinishedAt(System.currentTimeMillis());
                tk.setMessage(delivery != null ? "组合瞬态模型已交付,可登记到模型成果"
                        : "辨识完成但未找到组合模型交付Excel");
                Map<String, Object> sum = new LinkedHashMap<>();
                sum.put("runId", result.getOrDefault("runId", ""));
                sum.put("outputDirectory", outDir.getAbsolutePath());
                if (delivery != null) sum.put("deliveryWorkbookFile", delivery.getAbsolutePath());
                File fitCsv = findTc27TrainingFit(outDir);
                if (fitCsv != null) sum.put("trainingFitCsv", fitCsv.getAbsolutePath());
                tk.setResult(sum);
                emitLog(key, "TC27瞬态辨识完成" + (delivery != null ? ": " + delivery.getName() : "(无交付Excel)"));
            }
            store.saveTask(tk);
        } catch (Exception e) {
            log.error("TC27瞬态 {} 执行失败: {}", action, key, e);
            try {
                EngineModels.ModelingTask tk = store.getTask(task.getProjectId(), task.getId());
                if (tk != null) {
                    tk.setStatus(isPrepare ? EngineModels.ModelingTask.ST_READY : EngineModels.ModelingTask.ST_FAILED);
                    String rawMsg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    String fullMsg = (isPrepare ? "TC27瞬态数据准备失败: " : "TC27瞬态辨识失败: ") + rawMsg;
                    if (!isPrepare) {
                        tk.setFinishedAt(System.currentTimeMillis());
                        tk.setErrorKind(MatlabErrorDiagnostics.classify(fullMsg, EngineModels.ModelingTask.ERR_NUMERIC));
                    }
                    tk.setMessage(MatlabErrorDiagnostics.decorate(fullMsg));
                    store.saveTask(tk);
                }
            } catch (IOException io) {
                log.error("TC27瞬态状态写回失败", io);
            }
            emitLog(key, "TC27瞬态 " + action + " 失败: " + e.getMessage());
        } finally {
            running.remove(key + ":tc27t");
        }
    }

    /** dmg_tc27_transient_task.m 生成(TC27瞬态合同,含 dmg_jsonable 定义)。 */
    private void writeTc27TransientAdapter(File adapterDir, File programCopy) throws IOException {
        File f = new File(adapterDir, "dmg_tc27_transient_task.m");
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_tc27_transient_task(configFile)\n");
        m.append("% TC27 transient update adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
        m.append("rehash;\n");
        m.append("req = struct();\n");
        m.append("fld = fieldnames(c.request);\n");
        m.append("for k = 1:numel(fld), req.(fld{k}) = c.request.(fld{k}); end\n");
        m.append("if ~iscell(req.testHistoryFiles), req.testHistoryFiles = {}; end\n");
        m.append("r = Start_TC27_TransientModelUpdate_01(req);\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(matlabJsonableFn());
        Files.write(f.toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    /** dmg_tc27_task.m:JSON request → Start_TC27_SteadyModelUpdate_01 → JSON回写(ASCII安全)。 */
    private void writeTc27Adapter(File adapterDir, File programCopy) throws IOException {
        File f = new File(adapterDir, "dmg_tc27_task.m");
        if (f.exists()) return;
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_tc27_task(configFile)\n");
        m.append("% TC27 steady-model update adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
        m.append("rehash;\n");
        m.append("req = struct();\n");
        m.append("fld = fieldnames(c.request);\n");
        m.append("for k = 1:numel(fld), req.(fld{k}) = c.request.(fld{k}); end\n");
        m.append("if ~iscell(req.testPointFiles), req.testPointFiles = {}; end\n");
        m.append("if ~iscell(req.testHistoryFiles), req.testHistoryFiles = {}; end\n");
        m.append("r = Start_TC27_SteadyModelUpdate_01(req);\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(matlabJsonableFn());
        Files.write(f.toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    private String fileName0(String p) { return p == null ? "" : new File(p).getName(); }

    /**
     * 数据准备(F-01 preview):Start_TC24_01_PreprocessPreview(route, options),
     * 真实解析训练/测试 Excel 的工况分组(clusterSpan 等),结果回填 task.conditions。
     */
    public ModelingTask runPrepare(ModelingTask task) throws IOException {
        store.ensureTaskInputFiles(task); // 输入数据缺失(重新部署)时先从IginX分块备份恢复
        final String key = task.getId();
        // 准备也是一次MATLAB执行动作:立即落PREPARING+startedAt,运行记录行同步显示"准备中",完成后回"空闲"
        task.setStatus(ModelingTask.ST_PREPARING);
        task.setStartedAt(System.currentTimeMillis());
        task.setMessage("数据准备中(task=preview:解析工况与分组)");
        store.saveTask(task);
        emitLog(key, "发起数据准备(task=preview)");
        executor.submit(() -> {
            try {
                File programCopy = ensureTc24Source(task.getProjectId());
                File workDir = store.taskWorkDir(task.getProjectId(), task.getId());
                File adapterDir = new File(workDir, "adapter");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
                File prepDir = new File(workDir, "prepare");
                if (!prepDir.exists() && !prepDir.mkdirs()) throw new IOException("无法创建准备目录");
                // 程序合同禁止覆盖执行目录;同 runId 重跑时追加时间戳,旧会话保留可审计
                String prepRunId = uniqueRunId(prepDir, task.getRunId(), task);

                StringBuilder m = new StringBuilder();
                m.append("function r = dmg_tc24_task(configFile)\n");
                m.append("c = jsondecode(fileread(configFile));\n");
                m.append("addpath('").append(programCopy.getAbsolutePath().replace('\\', '/')).append("', '-begin');\n");
                m.append("rehash;\n");
                m.append("o = sht_tc24_estimation_options(c.route);\n");
                m.append("o.trainingFile = c.trainingFile;\n");
                m.append("if isfield(c,'testFile') && ~isempty(c.testFile)\n");
                m.append("    o.testFile = c.testFile;\n");
                m.append("end\n");
                m.append("o.outputDirectory = c.outputDirectory;\n");
                m.append("o.runId = c.runId;\n");
                m.append("o.plotEnabled = false;\n");
                // 先定义辅助函数，再调用
                m.append("function payload = dmg_collect_conditions(p)\n");
                m.append("    gids = cell(height(p.groups),1);\n");
                m.append("    for k = 1:height(p.groups), gids{k} = char(string(p.groups.group_id(k))); end\n");
                m.append("    ridx = p.groups.row_indices;\n");
                m.append("    if ~iscell(ridx), ridx = num2cell(ridx, 2); end\n");
                m.append("    rows = repmat(struct('id','','np',0,'ng',0,'wf',0,'samples',0,'group',''), height(p.trainingData), 1);\n");
                m.append("    for i = 1:height(p.trainingData)\n");
                m.append("        g = '';\n");
                m.append("        for k = 1:numel(ridx)\n");
                m.append("            if any(ridx{k}(:) == i), g = gids{k}; break; end\n");
                m.append("        end\n");
                m.append("        rows(i).id = dmg_tochar(p.trainingData.point_id(i));\n");
                m.append("        rows(i).np = double(p.trainingData.Np_mean(i));\n");
                m.append("        rows(i).ng = double(p.trainingData.Ng_mean(i));\n");
                m.append("        rows(i).wf = double(p.trainingData.Wf_mean(i));\n");
                m.append("        rows(i).samples = double(p.trainingData.sample_count(i));\n");
                m.append("        rows(i).group = g;\n");
                m.append("    end\n");
                m.append("    payload = jsonencode(struct('conditions', {rows}, 'groupCount', height(p.groups), ...\n");
                m.append("        'testCount', height(p.testData), 'previewFile', dmg_tochar(p.file)));\n");
                m.append("end\n");
                m.append("function s = dmg_tochar(v)\n");
                m.append("    if iscell(v), v = v{1}; end\n");
                m.append("    if isstring(v), v = char(v); end\n");
                m.append("    s = char(v);\n");
                m.append("end\n");
                // preview 结构体含 table,不能跨引擎返回;显式提取工况行为纯数值/字符串再 jsonencode
                m.append("p = Start_TC24_01_PreprocessPreview(c.route, o);\n");
                m.append("r = dmg_collect_conditions(p);\n");
                m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
                m.append("fwrite(fid, jsonencode(r), 'char');\n");
                m.append("fclose(fid);\n");
                m.append("end\n");
                Files.write(new File(adapterDir, "dmg_tc24_task.m").toPath(),
                        com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

                Map<String, Object> cfg = new LinkedHashMap<>();
                // dmg-cpp 侧 DmgCppModelingRunner.resolveFeature 按 cfg.task 分派:
                // preview -> F-01 preview(返回 conditions),缺省会落到 identify(结果无 conditions),
                // 导致界面"可复用"却无工况数据、无法进入系数辨识。MATLAB 适配器不读此键,加它无副作用。
                cfg.put("task", "preview");
                cfg.put("route", task.getRoute() == null ? "steady" : task.getRoute());
                cfg.put("trainingFile", abs(task.getTrainingFile()));
                cfg.put("testFile", task.getTestFile() == null || task.getTestFile().isEmpty()
                        ? "" : abs(task.getTestFile()));
                cfg.put("outputDirectory", prepDir.getAbsolutePath().replace('\\', '/'));
                cfg.put("runId", prepRunId);
                cfg.put("resultFile", new File(adapterDir, "prep-result.json").getAbsolutePath().replace('\\', '/'));
                File configFile = new File(adapterDir, "prep-config.json");
                Files.write(configFile.toPath(),
                        new com.fasterxml.jackson.databind.ObjectMapper()
                                .writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));

                ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_task",
                        new Object[]{configFile.getAbsolutePath()},
                        new File(workDir, "prepare.log"), enginePool,
                        new MatlabFunctionRunner.ProgressCancellationSink() {
                            @Override public void onProgress(String message) { emitLog(key, message); }
                            @Override public boolean isCancellationRequested() { return false; }
                        });
                running.put(key + ":prep", runner);
                Object result = runner.run();
                running.remove(key + ":prep");

                EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                Object payload = prepPayload(result, new File(adapterDir, "prep-result.json"));
                applyConditions(t, payload);
                t.setStatus(EngineModels.ModelingTask.ST_READY);
                // 只有真正解析出工况行才标"可复用";引擎结果缺 conditions 时如实提示,
                // 避免界面显示"可复用"却无数据、也无法进入系数辨识。
                if (t.getConditions() != null && !t.getConditions().isEmpty()) {
                    t.setPrepMessage("准备记录 PREP_01 · 数据、配置与运行包一致,可供本次辨识复用。");
                } else {
                    t.setPrepMessage("数据准备未返回工况行(引擎结果缺 conditions),请检查训练数据或重新准备数据。");
                }
                store.saveTask(t);
                emitLog(key, "数据准备完成");
            } catch (Exception e) {
                log.error("TC24 数据准备失败: {}", key, e);
                emitLog(key, "数据准备失败: " + e.getMessage());
                try {
                    EngineModels.ModelingTask t = store.getTask(task.getProjectId(), task.getId());
                    t.setStatus(EngineModels.ModelingTask.ST_READY);
                    t.setPrepMessage("数据准备失败:" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    store.saveTask(t);
                } catch (IOException io) {
                    log.error("准备状态写回失败", io);
                }
            }
        });
        return task;
    }

    /** 程序合同禁止覆盖执行目录;同 runId 重跑时追加时间戳后缀并回写任务(界面同步显示新runId)。 */
    private String uniqueRunId(File outputRoot, String runId, EngineModels.ModelingTask task) throws IOException {
        String base = runId == null || runId.trim().isEmpty() ? "WB_01" : runId.trim();
        if (!new File(outputRoot, base).exists()) return base;
        String bumped = base + '_' + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
        task.setRunId(bumped);
        store.saveTask(task);
        return bumped;
    }

    /** MATLAB 局部函数:递归把 table/string 等不可跨引擎类型转为可 jsonencode 的 struct/char。 */
    private String matlabJsonableFn() {
        StringBuilder h = new StringBuilder();
        h.append("function s = dmg_jsonable(v)\n");
        h.append("if isa(v,'table')\n");
        h.append("    s = dmg_jsonable(table2struct(v));\n");
        h.append("elseif isstruct(v)\n");
        h.append("    s = v;\n");
        h.append("    f = fieldnames(s);\n");
        h.append("    for i = 1:numel(s)\n");
        h.append("        for j = 1:numel(f)\n");
        h.append("            s(i).(f{j}) = dmg_jsonable(s(i).(f{j}));\n");
        h.append("        end\n");
        h.append("    end\n");
        h.append("elseif iscell(v)\n");
        h.append("    for i = 1:numel(v), v{i} = dmg_jsonable(v{i}); end\n");
        h.append("    s = v;\n");
        h.append("elseif isstring(v)\n");
        h.append("    s = char(v);\n");
        h.append("else\n");
        h.append("    s = v;\n");
        h.append("end\n");
        h.append("end\n");
        return h.toString();
    }

    /**
     * 引擎返回值优先;解析失败时回退读适配器直接写盘的 resultFile。
     *
     * <p>根因:适配器把同一 payload 既写进 resultFile,又作为函数返回值经 MATLAB Engine 字符串传回。
     * 单次 feval 返回字符串在约 128KB(2^17=131072)处被截断,大结果的 JSON 数组未闭合,
     * 报 "unexpected end-of-input; expected close marker for Array ... column 131073"。
     * resultFile 不经引擎字符串通道,是完整的。引擎返回 'ok' 等非 JSON 标量同样走回退。</p>
     */
    private Object prepPayload(Object runnerResult, File resultFile) throws IOException {
        com.fasterxml.jackson.databind.ObjectMapper om =
                new com.fasterxml.jackson.databind.ObjectMapper();
        String raw = runnerResult instanceof String ? (String) runnerResult : null;
        IOException engineFail = null;
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return om.readValue(raw.trim(), Map.class);
            } catch (IOException e) {
                engineFail = e;
                log.debug("引擎返回值非完整JSON,回退结果文件: {} ({})", resultFile, e.getMessage());
            }
        }
        if (resultFile != null && resultFile.isFile() && resultFile.length() > 0) {
            String fileRaw = com.tsinghua.matlab.MatlabCharset.read(resultFile.toPath());
            if (fileRaw != null && !fileRaw.trim().isEmpty()) {
                try {
                    return om.readValue(fileRaw.trim(), Map.class);
                } catch (IOException e) {
                    throw new IOException("结果解析失败(结果文件不可读) "
                            + resultFile.getAbsolutePath() + ": " + e.getMessage(), e);
                }
            }
        }
        if (engineFail != null) {
            boolean maybeTruncated = raw.length() >= 120000; // 贴近 128KB 上限的截断特征
            throw new IOException("结果解析失败(引擎返回值不可解析"
                    + (maybeTruncated ? ",疑似在约128KB处被截断且适配器未写出结果文件" : "")
                    + "): " + engineFail.getMessage(), engineFail);
        }
        return null;
    }

    /** 从 preview 返回结构中提取工况行(id/np/ng/wf/samples/group);结构未知时保留原始键值。 */
    @SuppressWarnings("unchecked")
    private void applyConditions(EngineModels.ModelingTask t, Object result) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (result instanceof Map) {
            Object rows = ((Map<String, Object>) result).get("conditions");
            if (rows == null) rows = ((Map<String, Object>) result).get("groups");
            if (rows instanceof List) {
                for (Object o : (List<Object>) rows) {
                    if (o instanceof Map) out.add((Map<String, Object>) o);
                }
            }
        }
        t.setConditions(out);
    }

    /** 读取本次任务实际下发给程序的配置(适配器 config.json 内容)。 */
    public Map<String, Object> readConfig(String projectId, String taskId) throws IOException {
        File workDir = store.taskWorkDir(projectId, taskId);
        for (String name : new String[]{"config.json", "uq-config.json", "prep-config.json"}) {
            File f = new File(new File(workDir, "adapter"), name);
            if (f.exists()) {
                return new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(f, Map.class);
            }
        }
        return null;
    }

    /* ---------- 内部 ---------- */

    /**
     * 输出预测(F-08:Start_TC24_00_Offline task='predict' → Start_SteadyModelPredict_01)。
     * 多工况逐条独立执行(图01-12:部分失败保留有效结果);选择UQ记录时经
     * posteriorOptions.workbookFile 做区间再传播(图01-24/02-07);异步,逐工况回写。
     */
    public EngineModels.PredictionRecord runPrediction(EngineModels.PredictionRecord rec) throws IOException {
        final String pid = rec.getProjectId();
        // 单工况兼容:老调用只填 inputs,包装为 P01
        if ((rec.getConditions() == null || rec.getConditions().isEmpty())
                && rec.getInputs() != null && !rec.getInputs().isEmpty()) {
            EngineModels.PredictionCondition c = new EngineModels.PredictionCondition();
            c.setId("P01");
            c.setInputs(rec.getInputs());
            c.setStatus("EXECUTING");
            rec.getConditions().add(c);
        }
        if (rec.getConditions() == null || rec.getConditions().isEmpty()) {
            throw new IOException("预测输入为空");
        }
        // 解析显式选择的UQ记录 → 交付 Excel(posteriorOptions.workbookFile)
        final String posteriorFile;
        if (rec.getUqRecordId() != null && !rec.getUqRecordId().isEmpty()) {
            EngineModels.UqRecord uq = store.getUqRecord(pid, rec.getUqRecordId());
            if (uq == null) {
                throw new IOException("所选UQ记录不存在;区间需来自实际计算,不能移植");
            }
            File uqDel = null;
            if (uq.getDeliveryFile() != null && new File(uq.getDeliveryFile()).isFile()) {
                uqDel = new File(uq.getDeliveryFile());
            } else {
                // 存量已完成记录 deliveryFile 空(旧版C++路径未回填):按任务目录/文件库定位交付并回写
                try { uqDel = findUqDeliveryForRecord(pid, uq); } catch (Exception ignore) { }
            }
            if (uqDel == null || !uqDel.isFile()) {
                throw new IOException("所选UQ记录尚无交付文件;区间需来自实际计算,不能移植"
                        + "(请先确认该评估已完成并产出交付Excel)");
            }
            posteriorFile = uqDel.getAbsolutePath();
        } else {
            posteriorFile = null;
        }
        for (EngineModels.PredictionCondition c : rec.getConditions()) {
            c.setStatus("EXECUTING");
        }
        rec.setStatus(EngineModels.PredictionRecord.ST_EXECUTING);
        rec.setMessage("预测执行中(0/" + rec.getConditions().size() + ")");
        store.savePrediction(rec);
        emitLog(pid, "发起输出预测(model=" + rec.getModelName() + ",工况数=" + rec.getConditions().size()
                + (posteriorFile != null ? ",含UQ区间传播" : ",确定性") + ")");

        final String uqId = rec.getUqRecordId();
        executor.submit(() -> {
            try {
                File programCopy = ensureTc24Source(pid);
                File workDir = store.taskWorkDir(pid, "predict");
                File adapterDir = new File(workDir, "adapter");
                if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
                String runId = "pred_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
                rec.setRunId(runId);
                store.savePrediction(rec);

                int done = 0;
                for (EngineModels.PredictionCondition cond : rec.getConditions()) {
                    File outDir = new File(workDir, "output_" + runId + "/" + cond.getId());
                    if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("无法创建预测输出目录");
                    try {
                        runSinglePrediction(programCopy, adapterDir, rec, cond, outDir, posteriorFile);
                    } catch (Exception ce) {
                        cond.setStatus("FAILED");
                        cond.setMessage("求解失败: " + (ce.getMessage() == null ? ce.getClass().getSimpleName() : ce.getMessage()));
                    }
                    cond.setFinishedAt(System.currentTimeMillis());
                    done++;
                    EngineModels.PredictionRecord fresh = findPrediction(pid, rec.getId());
                    if (fresh == null) fresh = rec;
                    fresh.setConditions(rec.getConditions());
                    fresh.setMessage("预测执行中(" + done + "/" + rec.getConditions().size() + ")");
                    store.savePrediction(fresh);
                    emitLog(pid, "工况 " + cond.getId() + " " + cond.getStatus());
                }

                EngineModels.PredictionRecord fresh = findPrediction(pid, rec.getId());
                if (fresh == null) fresh = rec;
                fresh.setRunId(runId);
                fresh.setUqRecordId(uqId);
                fresh.setFinishedAt(System.currentTimeMillis());
                long ok = rec.getConditions().stream().filter(c -> "COMPLETED".equals(c.getStatus())).count();
                if (ok == 0) {
                    fresh.setStatus(EngineModels.PredictionRecord.ST_FAILED);
                    fresh.setMessage("全部工况求解失败;详见各工况失败诊断");
                } else if (ok < rec.getConditions().size()) {
                    fresh.setStatus(EngineModels.PredictionRecord.ST_COMPLETED);
                    fresh.setMessage("已完成 " + ok + " / " + rec.getConditions().size()
                            + " 工况;失败工况保留诊断,不并入有效结果");
                } else {
                    fresh.setStatus(EngineModels.PredictionRecord.ST_COMPLETED);
                    fresh.setMessage(posteriorFile != null
                            ? "预测完成;区间来自所选UQ记录在新输入下的重新传播"
                            : "预测完成(确定性计算)");
                }
                if (!rec.getConditions().isEmpty()) {
                    fresh.setResult(rec.getConditions().get(0).getResult());
                }
                store.savePrediction(fresh);
                emitLog(pid, "输出预测结束: " + fresh.getStatus());
            } catch (Exception e) {
                log.error("输出预测失败: {}", pid, e);
                try {
                    EngineModels.PredictionRecord fresh = findPrediction(pid, rec.getId());
                    if (fresh == null) fresh = rec;
                    fresh.setStatus(EngineModels.PredictionRecord.ST_FAILED);
                    fresh.setFinishedAt(System.currentTimeMillis());
                    fresh.setMessage("预测失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    store.savePrediction(fresh);
                } catch (IOException io) {
                    log.error("预测失败状态写回失败", io);
                }
                emitLog(pid, "输出预测失败: " + e.getMessage());
            }
        });
        return rec;
    }

    /** 单工况预测:生成适配器与配置,同步执行,回填工况结果与输出Excel路径。 */
    private void runSinglePrediction(File programCopy, File adapterDir, EngineModels.PredictionRecord rec,
                                     EngineModels.PredictionCondition cond, File outDir,
                                     String posteriorFile) throws Exception {
        String programPath = programCopy.getAbsolutePath().replace('\\', '/');
        String adapterName = "dmg_tc24_predict.m";
        File adapterFile = new File(adapterDir, adapterName);
        if (!adapterFile.exists()) {
            StringBuilder m = new StringBuilder();
            m.append("function r = dmg_tc24_predict(configFile)\n");
            m.append("% TC24 接入适配器(独立稳态预测;由数据与模型一体化管理软件生成)\n");
            m.append("c = jsondecode(fileread(configFile));\n");
            m.append("addpath('").append(programPath).append("', '-begin');\n");
            m.append("rehash;\n");
            m.append("o = struct('runId', c.runId, 'outputDirectory', c.outputDirectory, 'plotEnabled', false);\n");
            m.append("posterior = [];\n");
            m.append("if isfield(c,'posteriorFile') && ~isempty(c.posteriorFile)\n");
            m.append("    posterior = struct('workbookFile', c.posteriorFile);\n");
            m.append("end\n");
            m.append("cfg = struct('task', 'predict', 'modelInput', c.modelInput, 'modelFile', c.modelFile, ...\n");
            m.append("    'posterior', posterior, 'options', o);\n");
            m.append("r = Start_TC24_00_Offline(cfg);\n");
            m.append("r = dmg_jsonable(r);\n");
            m.append("payload = jsonencode(r);\n");
            m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
            m.append("fwrite(fid, payload, 'char');\n");
            m.append("fclose(fid);\n");
            m.append("r = payload;\n");
            m.append("end\n");
            m.append(matlabJsonableFn());
            Files.write(adapterFile.toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
        }

        String condRunId = rec.getRunId() + "_" + cond.getId();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("modelInput", cond.getInputs());
        cfg.put("modelFile", abs(rec.getModelFile()));
        if (posteriorFile != null) cfg.put("posteriorFile", abs(posteriorFile));
        cfg.put("outputDirectory", outDir.getAbsolutePath().replace('\\', '/'));
        cfg.put("runId", condRunId);
        File resultFile = new File(adapterDir, "predict-" + cond.getId() + "-result.json");
        cfg.put("resultFile", resultFile.getAbsolutePath().replace('\\', '/'));

        File configFile = new File(adapterDir, "predict-" + cond.getId() + "-config.json");
        Files.write(configFile.toPath(),
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));

        ModelingTaskRunner runner = modelingRunnerFactory.create(adapterDir, "dmg_tc24_predict",
                new Object[]{configFile.getAbsolutePath()},
                new File(outDir.getParentFile(), "predict-" + cond.getId() + ".log"), enginePool,
                new MatlabFunctionRunner.ProgressCancellationSink() {
                    @Override public void onProgress(String message) { emitLog(rec.getProjectId(), message); }
                    @Override public boolean isCancellationRequested() { return false; }
                });
        Object result;
        try {
            result = runner.run();
        } catch (Exception ex) {
            String raw = ex.getMessage() == null ? "" : ex.getMessage();
            // MATLAB合同:UQ区间再传播的前提是确定性主解通过物理有效性检查(prediction.passed);
            // 主解诊断态时区间传播被拒,原始报错对用户过于隐晦,翻译为可操作建议
            if (raw.contains("posteriorOptions.workbookFile") || raw.contains("有效气路解")) {
                throw new IllegalStateException("主预测未通过物理有效性检查,无法进行UQ区间传播"
                        + "(区间再传播要求确定性解有效)。该工况可:1)不选UQ记录仅做确定性预测;"
                        + "2)调整工况输入至模型有效域后重试。原始错误: " + raw);
            }
            throw ex;
        }

        Object parsed = parseJsonFile(resultFile);
        String st = extractStatus(parsed instanceof Map ? parsed : result);
        Map<String, Object> summary = summarizeResult(parsed instanceof Map ? parsed : result, outDir);
        cond.setResult(summary);
        File excel = findPredictionExcel(outDir);
        if (excel != null) cond.setExcelFile(excel.getAbsolutePath());
        if (st != null && (st.contains("fail") || st.contains("error"))) {
            cond.setStatus("FAILED");
            cond.setMessage("程序返回失败状态: " + st);
        } else if ("completed_diagnostic".equalsIgnoreCase(st)) {
            cond.setStatus("COMPLETED");
            cond.setMessage("计算完成(诊断):部分输出未通过物理有效性检查,已如实标注");
        } else {
            cond.setStatus("COMPLETED");
            cond.setMessage(posteriorFile != null ? "确定性输出与区间计算完成" : "确定性计算完成");
        }
    }

    private File findPredictionExcel(File outDir) {
        File[] files = outDir.listFiles((d, n) -> n.endsWith(".xlsx"));
        if (files != null && files.length > 0) return files[0];
        File[] sub = outDir.listFiles(File::isDirectory);
        if (sub != null) {
            for (File d : sub) {
                File f = findPredictionExcel(d);
                if (f != null) return f;
            }
        }
        return null;
    }

    private EngineModels.PredictionRecord findPrediction(String pid, String id) throws IOException {
        for (EngineModels.PredictionRecord r : store.listPredictions(pid)) {
            if (id != null && id.equals(r.getId())) return r;
        }
        return null;
    }

    private Object parseJsonFile(File f) {
        if (!f.exists()) return null;
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(f, Object.class);
        } catch (IOException e) {
            log.warn("解析结果 JSON 失败: {}", f, e);
            return null;
        }
    }

    private File writeAdapterAndConfig(File adapterDir, File programCopy, EngineModels.ModelingTask task,
                                       File outputDir) throws IOException {
        String programPath = programCopy.getAbsolutePath().replace('\\', '/');

        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_tc24_task(configFile)\n");
        m.append("% TC24 接入适配器(由数据与模型一体化管理软件生成;合同见 R06 手册第6章)\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath('").append(programPath).append("', '-begin');\n");
        m.append("rehash;\n");
        m.append("o = sht_tc24_estimation_options(c.route);\n");
        m.append("o.trainingFile = c.trainingFile;\n");
        m.append("if isfield(c,'testFile') && ~isempty(c.testFile)\n");
        m.append("    o.testFile = c.testFile;\n");
        m.append("end\n");
        m.append("o.outputDirectory = c.outputDirectory;\n");
        m.append("o.runId = c.runId;\n");
        m.append("o.plotEnabled = false;\n");
        m.append("% 协作安全停止与检查点(合同:sht_tc24_run_control);directory=完整任务目录\n");
        m.append("o.directory = c.outputDirectory;\n");
        m.append("o.enableRunControl = true;\n");
        m.append("o.resume = false;\n");
        m.append("o.timingHistoryDirectory = fullfile(c.outputDirectory, 'timing_history');\n");
        m.append("cfg = struct('task', c.task, 'route', c.route, 'options', o);\n");
        m.append("r = Start_TC24_00_Offline(cfg);\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = payload;\n");
        m.append("end\n");
        m.append(matlabJsonableFn());
        Files.write(new File(adapterDir, "dmg_tc24_task.m").toPath(),
                com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("task", "identify");
        cfg.put("route", task.getRoute() == null ? "steady" : task.getRoute());
        cfg.put("trainingFile", abs(task.getTrainingFile()));
        cfg.put("testFile", task.getTestFile() == null || task.getTestFile().isEmpty()
                ? "" : abs(task.getTestFile()));
        cfg.put("outputDirectory", outputDir.getAbsolutePath().replace('\\', '/'));
        cfg.put("runId", task.getRunId() == null || task.getRunId().isEmpty() ? "WB_01" : task.getRunId());
        cfg.put("programRoot", programPath);
        cfg.put("resultFile", new File(adapterDir, "result.json").getAbsolutePath().replace('\\', '/'));
        File configFile = new File(adapterDir, "config.json");
        Files.write(configFile.toPath(),
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));
        return configFile;
    }

    private String abs(String path) {
        if (path == null) return "";
        File f = new File(path);
        if (!f.isFile()) return f.getAbsolutePath().replace('\\', '/');
        // 生产机 Excel COM 未启动时,MATLAB 按 sheet 名读 xlsx 依赖 docProps/app.xml 部件;
        // 交付程序(writetable)产出的 xlsx 缺该部件,会报"工作表名称 X 不存在或不受支持,
        // 请通过工作表索引指定"。统一在这里给所有传给 MATLAB 的 xlsx 补部件(内容零改动、幂等),
        // 一处覆盖预测/UQ/辨识的全部传入点,避免各调用点重复遗漏。
        File compat = XlsxDocPropsCompat.ensure(f,
                new File(f.getAbsoluteFile().getParentFile(), ".dmg-docprops-compat"));
        return compat.getAbsolutePath().replace('\\', '/');
    }

    /** UQ 适配器:task='uq',options 走 sht_tc24_b_config 集中默认再覆盖业务字段;particleCount 允许 512/1024。 */
    private File writeUqAdapterAndConfig(File adapterDir, File programCopy, EngineModels.ModelingTask task,
                                         String method, String deterministicWorkbook, File uqOutputDir,
                                         Integer particleCount) throws IOException {
        String programPath = programCopy.getAbsolutePath().replace('\\', '/');

        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_tc24_task(configFile)\n");
        m.append("% TC24 接入适配器(UQ;由数据与模型一体化管理软件生成;合同见 R06 手册第6章)\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath('").append(programPath).append("', '-begin');\n");
        m.append("rehash;\n");
        m.append("o = sht_tc24_b_config();\n");
        // sht_tc24_b_config 默认 route='transient_instant';必须覆盖为任务实际路线,
        // 否则加载确定性交付Excel时报 RouteMismatch(steady vs transient_instant)
        m.append("o.route = c.route;\n");
        m.append("if isfield(c,'particleCount') && ~isempty(c.particleCount)\n");
        m.append("    o.particleCount = double(c.particleCount);\n");
        m.append("end\n");
        m.append("o.trainingFile = c.trainingFile;\n");
        m.append("if isfield(c,'testFile') && ~isempty(c.testFile)\n");
        m.append("    o.testFile = c.testFile;\n");
        m.append("end\n");
        m.append("o.deterministicWorkbookFile = c.deterministicWorkbookFile;\n");
        m.append("o.outputDirectory = c.outputDirectory;\n");
        m.append("o.runId = c.runId;\n");
        m.append("o.plotEnabled = false;\n");
        m.append("o.progressCallback = [];\n");
        m.append("o.resume = false;\n");
        m.append("cfg = struct('task', c.task, 'method', c.method, 'options', o);\n");
        m.append("r = Start_TC24_00_Offline(cfg);\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = payload;\n");
        m.append("end\n");
        m.append(matlabJsonableFn());
        Files.write(new File(adapterDir, "dmg_tc24_task.m").toPath(),
                com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("task", "uq");
        cfg.put("method", method);
        cfg.put("route", task.getRoute() == null ? "steady" : task.getRoute());
        if (particleCount != null) cfg.put("particleCount", particleCount);
        // 自演化任务没有trainingFile,观测数据在identificationFile(架次测量Excel)
        cfg.put("trainingFile", abs("evolution".equals(task.getKind())
                ? task.getIdentificationFile() : task.getTrainingFile()));
        cfg.put("testFile", task.getTestFile() == null || task.getTestFile().isEmpty()
                ? "" : abs(task.getTestFile()));
        cfg.put("deterministicWorkbookFile", abs(deterministicWorkbook));
        cfg.put("outputDirectory", uqOutputDir.getAbsolutePath().replace('\\', '/'));
        cfg.put("runId", task.getUqRunId());
        cfg.put("resultFile", new File(adapterDir, "uq-result.json").getAbsolutePath().replace('\\', '/'));
        File configFile = new File(adapterDir, "uq-config.json");
        Files.write(configFile.toPath(),
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg));
        return configFile;
    }

    /** 从程序返回 struct(status 字段)或 result.json 摘要中提取执行状态。 */
    private String extractStatus(Object result) {
        if (result instanceof Map) {
            Object st = ((Map<?, ?>) result).get("status");
            if (st != null) return String.valueOf(st).toLowerCase();
        }
        return null;
    }

    /** 结果摘要:优先取引擎返回的 struct(转 Map),辅以扫描输出目录中的正式交付 Excel。 */
    private Map<String, Object> summarizeResult(Object result, File outputDir) {
        Map<String, Object> summary = new LinkedHashMap<>();
        if (result instanceof Map) {
            Map<?, ?> raw = (Map<?, ?>) result;
            for (Map.Entry<?, ?> e : raw.entrySet()) {
                Object v = e.getValue();
                if (v == null || v instanceof Number || v instanceof String || v instanceof Boolean) {
                    summary.put(String.valueOf(e.getKey()), v);
                } else if (v instanceof Map) {
                    // 只保留一层嵌套的标量字段(如 output/execution),避免任务文件膨胀
                    Map<String, Object> inner = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> en : ((Map<?, ?>) v).entrySet()) {
                        Object iv = en.getValue();
                        if (iv == null || iv instanceof Number || iv instanceof String || iv instanceof Boolean) {
                            inner.put(String.valueOf(en.getKey()), iv);
                        }
                    }
                    if (!inner.isEmpty()) summary.put(String.valueOf(e.getKey()), inner);
                }
            }
        }
        try (Stream<Path> files = Files.list(outputDir.toPath())) {
            List<String> xlsx = files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".xlsx")).collect(Collectors.toList());
            if (!xlsx.isEmpty()) summary.put("outputFiles", xlsx);
            summary.put("outputDirectory", outputDir.getAbsolutePath());
        } catch (IOException e) {
            log.warn("扫描输出目录失败", e);
        }
        return summary;
    }

    private void emitLog(String taskId, String line) {
        // 统一修复 MATLAB 中文乱码：覆盖任务日志缓冲、logTail 回放与 SSE 实时推送。
        line = MojibakeUtil.repair(line);
        MatlabLogRing.append(line);
        List<String> buf = logBuffers.get(taskId);
        if (buf == null) return;
        synchronized (buf) {
            buf.add(line);
            if (buf.size() > 200) buf.remove(0);
        }
        
        // 推送到SSE监听器
        SseEmitter emitter = uqLogEmitters.get(taskId);
        if (emitter != null) {
            try {
                emitter.send(SseEmitter.event().data(line));
            } catch (Exception e) {
                log.warn("发送UQ日志到SSE失败: {}", taskId, e);
                uqLogEmitters.remove(taskId);
                try {
                    emitter.complete();
                } catch (Exception ce) {
                    log.warn("关闭SSE发射器失败", ce);
                }
            }
        }
    }

    private static void copyRecursively(Path src, Path dest) throws IOException {
        Files.walkFileTree(src, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dest.resolve(src.relativize(dir)));
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Files.copy(file, dest.resolve(src.relativize(file)),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteRecursively(File f) throws IOException {
        if (!f.exists()) return;
        try (Stream<Path> walk = Files.walk(f.toPath())) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }
}
