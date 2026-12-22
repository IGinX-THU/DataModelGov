package com.tsinghua.engine;

import com.mathworks.engine.MatlabEngine;
import com.tsinghua.auth.util.AuthUtil;
import com.tsinghua.dmgcpp.DmgCppClient;
import com.tsinghua.dmgcpp.DmgCppServerManager;
import com.tsinghua.dmgcpp.DmgCppStatusMapper;
import com.tsinghua.matlab.MatlabNativeLibrary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * 数字试车台接入层(第四批):
 *   F-11 全模式人工操纵仿真 — sht_fullmode_session 会话合同(prepare→begin→submit命令→advance分块推进→save/result/close)。
 *   F-09 设计点配置 — sht_design_point_task('solve'/'commit'/'inspect')任务式。
 *   F-10 起动停车模型构造 — sht_startstop_modeling_task(prepare→runStage链→savepackage)任务式。
 *
 * 全模式会话与AFO同款:persistent单例、每会话专用MATLAB引擎;推进循环在单线程executor上
 * 分块advance(80步=2s),块间处理命令队列并刷新status.json(前端只读文件,不占引擎)。
 * 设计点/起动停车为一次性任务:专用引擎执行后关闭,结果JSON落任务目录。
 */
@Slf4j
@Service
public class TestbenchService {

    @Autowired
    private EngineProjectStore store;

    @Autowired
    private EngineTestbenchRecordService testbenchRecordService;

    @Autowired(required = false)
    private DmgCppClient dmgCppClient;

    @Autowired(required = false)
    private DmgCppServerManager dmgCppServer;

    private static final String R06_IN_CLASSPATH = "matlab/delivery/programs";
    private static final String PROG_SUBDIR = "m_program_adaptive_tune";

    private boolean isDmgCppActive() {
        return dmgCppClient != null && dmgCppServer != null && dmgCppServer.isAvailable();
    }

    /** engine.mode 是否为 cpp（单引擎语义：cpp 模式只走 dmg-server，不回退 MATLAB）。 */
    private boolean isCppEngine() {
        return "cpp".equalsIgnoreCase(engineMode);
    }

    /** cpp 模式硬校验：dmg-server 未就绪直接报错，绝不回退 MATLAB。 */
    private void requireCppEngineReady() throws IOException {
        if (isCppEngine() && !isDmgCppActive()) {
            throw new IOException("engine.mode=cpp 但 dmg-server 未就绪（单引擎模式，不回退 MATLAB）；"
                    + "请查看 DataModelGov-cpp/logs/dmg-server.log");
        }
    }

    /** 交付树根可配置解析(engine.r06.root):磁盘路径优先,classpath/内置资源/jar 兜底。 */
    @Autowired(required = false)
    private DeliveryTreeLocator deliveryTree;

    /** 交付树 programs 层 classpath 基准(配置 classpath 模式时跟随配置)。 */
    private String r06ProgramsBase() {
        return deliveryTree != null ? deliveryTree.classpathProgramsBase() : R06_IN_CLASSPATH;
    }

    /** 配置的磁盘交付树 programs 层;未配置或无效返回 null。 */
    private File deliveryProgramsDir() {
        return deliveryTree != null ? deliveryTree.programsDir() : null;
    }

    /* ---------- 全模式会话(F-11) ---------- */

    private final Object fmLock = new Object();
    private volatile FullmodeSession fmSession;
    private final ExecutorService fmExecutor = Executors.newSingleThreadExecutor();
    private final ConcurrentLinkedQueue<Map<String, Object>> fmCommands = new ConcurrentLinkedQueue<>();

    static class FullmodeSession {
        String projectId;
        String runId;
        String engineId;
        /** 会话发起人(用户名);仅发起人或管理员可 run/command/close */
        String initiatorUser;
        String outputDir;
        String adapterDir;
        /** PREPARING / READY / RUNNING / PAUSED / ENDED / FAILED / CLOSED */
        volatile String phase = "PREPARING";
        volatile String message = "";
        volatile String error;
        volatile boolean stopRequested;
        Long createdAt;
        Long finishedAt;
        Map<String, Object> config;
        String programDir;
        MatlabEngine engine;
        /** true=本会话由 DataModelGov-cpp dmg-server 执行 */
        boolean cpp;
    }

    /* ---------- 一次性任务(F-09/F-10) ---------- */

    private final Map<String, TaskRun> taskRuns = new ConcurrentHashMap<>();
    /** 任务执行线程池:懒初始化,线程数跟随 matlab.engine.pool-size(下限2,保证准备/提交通道不被计算占满) */
    private volatile ExecutorService taskExecutor;

    @org.springframework.beans.factory.annotation.Value("${matlab.engine.home:}")
    private String matlabHome;

    // 引擎池最大并发数(与 program-run/TC24 接入层同键;此前写死1导致第二个任务排队)
    @org.springframework.beans.factory.annotation.Value("${matlab.engine.pool-size:4}")
    private int enginePoolSize;

    @org.springframework.beans.factory.annotation.Value("${engine.mode:cpp}")
    private String engineMode;

    /** 引擎模式静态镜像:供 static 工具方法(applyProgramPatches 等)判断。 */
    private static volatile String STATIC_ENGINE_MODE = "cpp";

    @javax.annotation.PostConstruct
    private void syncEngineModeStatic() {
        STATIC_ENGINE_MODE = engineMode;
    }

    /** cpp 模式下 C++ 不执行 .m:MATLAB 补丁与 mtime 刷新整个跳过。 */
    static boolean matlabPatchesNeeded() {
        return !"cpp".equalsIgnoreCase(STATIC_ENGINE_MODE);
    }

    private volatile com.tsinghua.matlab.MatlabEnginePool enginePool;

    /** 一次性任务引擎池(懒加载,尚未创建时为 null),供工作台状态聚合读取。 */
    public com.tsinghua.matlab.MatlabEnginePool enginePoolRef() {
        return enginePool;
    }

    /** 全模式会话当前独占的引擎数(0/1),该引擎不走共享池。 */
    public int sessionEngineCount() {
        FullmodeSession s = fmSession;
        return s != null && s.engine != null ? 1 : 0;
    }

    private synchronized ExecutorService taskExecutor() {
        if (taskExecutor == null) {
            taskExecutor = Executors.newFixedThreadPool(Math.max(2, enginePoolSize));
        }
        return taskExecutor;
    }

    /** 任务执行引擎池(懒加载;起动停车/设计点任务并行借用,stdout自动落盘+回调)。 */
    private com.tsinghua.matlab.MatlabEnginePool requirePool() {
        if (!"matlab".equalsIgnoreCase(engineMode)) {
            throw new IllegalStateException("当前 engine.mode=" + engineMode
                    + "，MATLAB 引擎池未启用（仅 engine.mode=matlab 时预热/可用）");
        }
        if (enginePool == null) {
            synchronized (this) {
                if (enginePool == null) {
                    enginePool = new com.tsinghua.matlab.MatlabEnginePool(Math.max(1, enginePoolSize), matlabHome);
                    log.info("试车台接入层 MATLAB 引擎池已创建(懒加载): poolSize={}", Math.max(1, enginePoolSize));
                }
            }
        }
        return enginePool;
    }

    static class TaskRun {
        String projectId;
        String taskId;
        /** design_point | startstop */
        String kind;
        String taskDirectory;
        String adapterDir;
        volatile String phase = "PREPARING";
        volatile String message = "";
        volatile String error;
        Long createdAt;
        Long finishedAt;
        Map<String, Object> config;
        MatlabEngine engine;
        /** true=本任务由 DataModelGov-cpp /v1/tasks 执行 */
        boolean cpp;
        /** dmg-server 返回的 jobId */
        String cppJobId;
        /** 安全停止请求(效果07-20):置位后MATLAB在当前阶段完成后协同退出;可撤销。 */
        volatile boolean stopRequested;
        /** MATLAB stdout 环形缓冲(约200KB),状态接口取尾部给前端显示 */
        final StringBuilder logBuf = new StringBuilder();

        void appendLog(String line) {
            if (line == null || line.isEmpty()) return;
            synchronized (logBuf) {
                logBuf.append(line).append('\n');
                if (logBuf.length() > 200000) logBuf.delete(0, logBuf.length() - 100000);
            }
        }

        String logTail(int n) {
            synchronized (logBuf) {
                String s = logBuf.toString();
                if (s.isEmpty()) return "";
                String[] lines = s.split("\n", -1);
                int from = Math.max(0, lines.length - n);
                StringBuilder b = new StringBuilder();
                for (int i = from; i < lines.length; i++) { if (i > from) b.append('\n'); b.append(lines[i]); }
                return b.toString();
            }
        }
    }

    @PostConstruct
    void init() {
        log.info("数字试车台接入层就绪(F-09设计点/F-10起动停车/F-11全模式会话)");
        if (isCppEngine() || isDmgCppActive()) {
            log.info("试车台使用 DataModelGov-cpp 引擎(engine.mode=cpp)，跳过 MATLAB 原生库预热");
            return;
        }
        // 提前注入MATLAB原生库路径(与AfoService一致,保证首次会话引擎可用)
        try {
            MatlabNativeLibrary.prepare(null);
        } catch (Exception e) {
            log.warn("MATLAB原生库路径注入失败(引擎启动时再探测)", e);
        }
    }

    /* ================= 全模式会话(F-11) ================= */

    public Map<String, Object> fullmodeStatus(String projectId) throws IOException {
        FullmodeSession s = fmSession;
        Map<String, Object> out = new LinkedHashMap<>();
        if (s == null) {
            out.put("phase", "IDLE");
            out.put("message", "无活动会话");
            return out;
        }
        // 会话可见性按项目隔离,但如实披露占用方,避免用户发起准备时无声卡死
        if (projectId != null && !projectId.equals(s.projectId)) {
            out.put("phase", "IDLE");
            out.put("occupied", true);
            out.put("occupantProjectId", s.projectId);
            out.put("initiatorUser", s.initiatorUser);
            out.put("runId", s.runId);
            out.put("phaseOfOccupying", s.phase);
            out.put("message", "全模式通道被项目[" + s.projectId + "]的会话占用(发起人:"
                    + s.initiatorUser + ",runId=" + s.runId + "),请等待其结束并关闭后再发起");
            return out;
        }
        out.put("runId", s.runId);
        out.put("engineId", s.engineId);
        out.put("phase", s.phase);
        out.put("message", s.message);
        out.put("error", s.error);
        out.put("config", s.config);
        // 发起人披露:前端据此隐藏非授权用户的操作按钮(后端仍强制校验)
        out.put("initiatorUser", s.initiatorUser);
        // 运行中状态以适配器原子写的 status.json 为准(含lifecycle/time/操纵回执等)
        File sf = new File(s.adapterDir, "status.json");
        if (sf.exists()) {
            try {
                Object liveObj = new com.fasterxml.jackson.databind.ObjectMapper().readValue(sf, Object.class);
                out.put("live", liveObj);
                // C++ 路径的 stop/步数耗尽/物理停转由 worker 直接写 status.json(lifecycle=terminated),
                // 不经过 Java 的 terminateFullmode,内存 s.phase 会永远停在 RUNNING——前端据此显示
                // "仿真运行中"且拒绝关闭。读 live 时把 C++ 终态同步回 phase/message,与 MATLAB 同口径。
                if (s.cpp && liveObj instanceof Map) {
                    Map<?, ?> live = (Map<?, ?>) liveObj;
                    String lifecycle = String.valueOf(live.get("lifecycle"));
                    // C++ worker 的 pause 命令只写 inbox,不回写 Java 内存 s.phase;
                    // 这里把 worker 已落盘的 paused 相位同步回 phase,前端据此把暂停按钮切成"继续"。
                    // 与 terminated/failed 同步同口径,仅在相位变化时落盘,避免轮询重复写索引。
                    if ("paused".equals(lifecycle) && !"PAUSED".equals(s.phase)) {
                        s.phase = "PAUSED";
                        s.message = "已暂停(保持状态)";
                        out.put("phase", s.phase);
                        out.put("message", s.message);
                        writeFullmodeIndex(s);
                    } else if ("terminated".equals(lifecycle)) {
                        s.phase = "ENDED";
                        String reason = String.valueOf(live.get("stopReason"));
                        s.message = "仿真已结束(C++终止推进"
                                + (reason == null || reason.isEmpty() || "null".equals(reason) ? "" : ": " + reason) + ")";
                        out.put("phase", s.phase);
                        out.put("message", s.message);
                        writeFullmodeIndex(s);
                    } else if ("failed".equalsIgnoreCase(lifecycle) || "error".equalsIgnoreCase(lifecycle)) {
                        s.phase = "FAILED";
                        s.message = "仿真失败(C++会话 lifecycle=" + lifecycle + ")";
                        Object errObj = live.get("error");
                        s.error = errObj == null ? null : String.valueOf(errObj);
                        out.put("phase", s.phase);
                        out.put("message", s.message);
                        out.put("error", s.error);
                        writeFullmodeIndex(s);
                    }
                }
            } catch (Exception e) {
                log.debug("fullmode status.json 读取中(可能正在原子替换)", e);
            }
        }
        return out;
    }

    public Map<String, Object> fullmodePrepare(String projectId, Map<String, Object> cfg) throws IOException {
        synchronized (fmLock) {
            FullmodeSession cur = fmSession;
            if (cur != null && !isTerminal(cur.phase)) {
                // READY态允许"重新准备"(效果图08-02):尚未推进,自动关闭旧会话后重建;
                // RUNNING/PAUSED仍要求先结束计算/关闭会话,不允许静默丢弃推进状态
                if ("READY".equals(cur.phase)) {
                    checkFullmodeOperator(cur); // 替换他人会话同样视为操作,须发起人或管理员
                    log.info("全模式重新准备: 自动关闭未推进的READY会话 runId={}", cur.runId);
                    if (cur.engine != null) {
                        try { fevalFullmode(cur, "close", null); } catch (Exception e) { log.warn("fullmode close失败(仍关闭引擎)", e); }
                        closeEngine(cur.engine);
                        cur.engine = null;
                    }
                    cur.phase = "CLOSED";
                    cur.message = "被重新准备替换";
                    writeFullmodeIndex(cur);
                } else {
                    // 占用方归属(可能是其他项目的会话):让发起人知道在等谁
                    throw new IllegalStateException("已有全模式会话在" + cur.phase + "(runId=" + cur.runId
                            + ",由用户[" + cur.initiatorUser + "]在项目[" + cur.projectId + "]发起),请先等待其结束并关闭");
                }
            } else if (cur != null && cur.engine != null) {
                // 终态会话(已结束/失败)重新准备:释放上一会话引擎进程,避免 MATLAB 实例泄漏累积
                // (实例堆积到临界后新 MATLAB 起不来,startMatlab 无超时,prepare 表现为永久卡在"准备初态")
                log.info("全模式重新准备: 释放终态会话残留引擎 runId={}", cur.runId);
                closeEngine(cur.engine);
                cur.engine = null;
            }
            String runId = "FM-" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            File workDir = store.testbenchWorkDir(projectId, runId);
            File adapterDir = new File(workDir, "adapter");
            if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录: " + adapterDir);

            FullmodeSession s = new FullmodeSession();
            s.projectId = projectId;
            s.runId = runId;
            s.engineId = String.valueOf(cfg.getOrDefault("engineId", "ENGINE-001"));
            // 合同输出目录由会话save时使用;Java侧不预创建(避免时序冲突)
            s.outputDir = workDir.getAbsolutePath();
            s.adapterDir = adapterDir.getAbsolutePath();
            s.createdAt = System.currentTimeMillis();
            s.config = cfg;
            s.initiatorUser = AuthUtil.getCurrentUsername();
            s.cpp = isCppEngine();
            if (s.cpp) requireCppEngineReady();
            s.message = "准备全模式运行资产";
            fmSession = s;
            writeFullmodeIndex(s);
            fmExecutor.submit(() -> fullmodeExec(s, "prepare", null));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("runId", runId);
            out.put("phase", s.phase);
            return out;
        }
    }

    /** 开始推进循环(READY→RUNNING;分块advance,块间处理命令并刷新status.json)。 */
    public Map<String, Object> fullmodeRun(String projectId) throws IOException {
        FullmodeSession s = requireFullmode(projectId);
        checkFullmodeOperator(s);
        if (s.cpp) {
            // 从 PAUSED 恢复必须下发 resume:worker 的 run 分支走 sess.begin(),
            // 而 begin 只允许 prepared 态,paused 态会抛 "Only a prepared session can begin.",
            // 导致点「继续」无反应;prepared/READY 才下发 run。
            boolean resuming = "PAUSED".equals(s.phase);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("phase", "RUNNING");
            s.phase = "RUNNING";
            s.message = resuming ? "C++仿真恢复推进中" : "C++仿真运行中";
            writeFullmodeIndex(s);
            try {
                Map<String, Object> cmd = new LinkedHashMap<>();
                cmd.put("kind", resuming ? "resume" : "run");
                if (resuming) cmd.put("action", "resume");
                writeCppInboxCommand(s, cmd);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("C++推进命令下发失败: " + e.getMessage(), e);
            }
            return out;
        }
        if (!"READY".equals(s.phase) && !"PAUSED".equals(s.phase)) {
            throw new IllegalStateException("当前会话状态为" + s.phase + ",需要READY/PAUSED");
        }
        if ("PAUSED".equals(s.phase)) {
            // resume:先engine内resume再进入循环
            s.phase = "RUNNING";
            s.message = "仿真运行中";
            writeFullmodeIndex(s);
            log.info("全模式推进恢复: runId={}", s.runId);
            fmExecutor.submit(() -> fullmodeResumeThenLoop(s));
        } else {
            s.phase = "RUNNING";
            s.message = "仿真运行中";
            writeFullmodeIndex(s);
            log.info("全模式推进启动: runId={} engineId={}", s.runId, s.engineId);
            fmExecutor.submit(() -> fullmodeLoop(s));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("phase", s.phase);
        return out;
    }

    private void fullmodeResumeThenLoop(FullmodeSession s) {
        try {
            fevalFullmode(s, "resume", null);
        } catch (Exception e) {
            log.warn("fullmode resume失败(继续推进)", e);
        }
        fullmodeLoop(s);
    }

    private void fullmodeLoop(FullmodeSession s) {
        try {
            int chunkSteps = 80; // 0.025s × 80 = 2s仿真时间/块
            while ("RUNNING".equals(s.phase)) {
                // 块间命令处理(pause/terminate在此同步;其余submit入会话)
                Map<String, Object> cmd;
                boolean terminating = false;
                while ((cmd = fmCommands.poll()) != null) {
                    String kind = String.valueOf(cmd.get("kind"));
                    log.info("全模式命令消费(块间): runId={} kind={}", s.runId, kind);
                    if ("pause".equals(kind)) {
                        fevalFullmode(s, "pause", null);
                        s.phase = "PAUSED";
                        s.message = "已暂停(保持状态)";
                        writeFullmodeIndex(s);
                        refreshFullmodeStatusFile(s);
                        return;
                    }
                    if ("stop".equals(kind)) {
                        // 「结束计算」不是发动机停车:旧实现把它翻成 normal_stop(正常停车链:
                        // 回慢车冷却→断油→惰转→物理停转),一旦已经断油(mode=shutdown)或断油闭锁,
                        // submit 必被拒 —— ① cutLatched 守卫拒绝除 acknowledge_cutoff 外的一切命令;
                        // ② normal_stop 自身要求当前在 idle/run/idle_handover。被拒后 stopRequested
                        // 却已置位,循环只能一直空转到步数预算(约2000s仿真时间)才收尾,表现为「结束不了」。
                        // 会话合同为操作员终止计算提供了 terminate(lifecycle=terminated,
                        // stopReason=operator_numerical_stop):不改发动机状态机,收尾仍走 save→result→close。
                        terminateFullmode(s, "结束计算:终止推进(不等物理停转)");
                        s.stopRequested = true;
                        terminating = true;
                        break;
                    }
                    Map<String, Object> sub = new LinkedHashMap<>();
                    sub.put("requestId", "dm_" + UUID.randomUUID().toString().substring(0, 8));
                    sub.put("action", kind);
                    Object v = cmd.get("value");
                    if (v != null) sub.put("value", v);
                    Object receipt = fevalFullmode(s, "submit", sub);
                    if (receipt instanceof Map && "rejected".equals(String.valueOf(((Map<?, ?>) receipt).get("state")))) {
                        log.warn("全模式命令被会话拒绝: runId={} action={} reason={}",
                                s.runId, sub.get("action"), ((Map<?, ?>) receipt).get("reason"));
                    }
                }
                if (terminating) break;
                Map<String, Object> adv = new LinkedHashMap<>();
                adv.put("n", chunkSteps);
                fevalFullmode(s, "advance", adv);
                Map<String, Object> st = fevalFullmode(s, "status", null);
                writeStatusFile(s, st);
                Object lc = st.get("lifecycle");
                if (lc != null && !"running".equals(String.valueOf(lc))) {
                    break; // 会话自身终止(数值终止/数值失败/步数预算)
                }
                // 会话合同里物理停转不改变lifecycle;结束计算已受理时停转即收尾保存,
                // 否则会空转推进已停车的发动机直到步数预算(约2000s仿真时间)才结束
                if (s.stopRequested && Boolean.parseBoolean(String.valueOf(st.get("physicalStop")))) {
                    log.info("全模式结束计算已物理停转,停止推进并保存: runId={} timeS={}", s.runId, st.get("timeS"));
                    break;
                }
            }
            // 收尾:save→result→close
            if (!"PAUSED".equals(s.phase)) {
                finalizeFullmode(s, "仿真结束;保存Excel与快照");
            }
        } catch (Exception e) {
            log.error("fullmode推进失败: {}", s.runId, e);
            s.phase = "FAILED";
            s.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            s.message = "运行失败";
            s.finishedAt = System.currentTimeMillis();
            closeEngine(s.engine);
            s.engine = null;
            writeFullmodeIndex(s);
        }
    }

    /** 结束计算用的即时终止:会话合同 terminate 会把 lifecycle 置 terminated(不影响 runtime/轨迹),
     *  与 normal_stop 的物理停车链完全分离;失败不抛出,由收尾流程统一兜底(save→result→close)。 */
    private void terminateFullmode(FullmodeSession s, String reason) {
        if (s == null || s.engine == null) return;
        try {
            fevalFullmode(s, "terminate", null);
            log.info("全模式终止推进: runId={} reason={}", s.runId, reason);
            logLine(s, reason);
        } catch (Exception e) {
            log.warn("全模式 terminate 调用失败(继续收尾): runId={} {}", s.runId, e.getMessage());
        }
    }

    private void finalizeFullmode(FullmodeSession s, String msg) {
        try {
            s.message = msg;
            logLine(s, "保存结果(Excel/快照/result)");
            Map<String, Object> saveCmd = new LinkedHashMap<>();
            // save 合同拒绝覆盖已有 fullmode_snapshot.mat / fullmode_results.xlsx:
            // 暂停时点过「保存当前结果」会占用 outputDir/save,收尾再写同一目录必失败,
            // 于是会话卡在「收尾失败」。此时收尾换独立目录,交互保存的产物原样保留。
            File saveDir = new File(s.outputDir, "save");
            if (new File(saveDir, "fullmode_snapshot.mat").isFile()
                    || new File(saveDir, "fullmode_results.xlsx").isFile()) {
                saveDir = new File(s.outputDir, "save-end-"
                        + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date()));
                log.info("全模式收尾保存换独立目录(交互保存已占用 save/): runId={} dir={}", s.runId, saveDir.getName());
            }
            saveCmd.put("folder", saveDir.getAbsolutePath().replace('\\', '/'));
            fevalFullmode(s, "save", saveCmd);
            fevalFullmode(s, "result", null);
            fevalFullmode(s, "close", null);
            s.phase = "ENDED";
            s.message = "运行结束;结果已保存";
            s.finishedAt = System.currentTimeMillis();
        } catch (Exception e) {
            log.error("fullmode收尾失败: {}", s.runId, e);
            s.phase = "FAILED";
            s.error = e.getMessage();
            s.message = "收尾失败";
            s.finishedAt = System.currentTimeMillis();
        } finally {
            closeEngine(s.engine);
            s.engine = null;
            writeFullmodeIndex(s);
        }
    }

    /** 命令:pause即时;save在暂停时即时保存;stop/操纵类入块间队列;恢复推进必须走run(队列只在推进循环中被消费)。 */
    public Map<String, Object> fullmodeCommand(String projectId, String kind, Object value) throws IOException {
        FullmodeSession s = requireFullmode(projectId);
        checkFullmodeOperator(s);
        if (!"RUNNING".equals(s.phase) && !"READY".equals(s.phase) && !"PAUSED".equals(s.phase)) {
            throw new IllegalStateException("当前状态" + s.phase + "不接受命令");
        }
        if (s.cpp) {
            Map<String, Object> out = new LinkedHashMap<>();
            if ("resume".equals(kind)) return fullmodeRun(projectId);
            Map<String, Object> cmd = new LinkedHashMap<>();
            cmd.put("kind", kind);
            cmd.put("action", kind);
            if (value != null) cmd.put("value", value);
            if ("save".equals(kind)) {
                if (!"PAUSED".equals(s.phase)) throw new IllegalStateException("暂停后才能保存完整快照;运行中请先暂停");
                cmd.put("folder", new File(s.outputDir, "save").getAbsolutePath().replace('\\', '/'));
            }
            writeCppInboxCommand(s, cmd);
            out.put("accepted", true);
            out.put("note", "C++引擎命令已写入inbox");
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if ("save".equals(kind)) {
            if (!"PAUSED".equals(s.phase)) {
                throw new IllegalStateException("暂停后才能保存完整快照;运行中请先暂停");
            }
            try {
                Map<String, Object> saveCmd = new LinkedHashMap<>();
                saveCmd.put("folder", new File(s.outputDir, "save").getAbsolutePath().replace('\\', '/'));
                fevalFullmode(s, "save", saveCmd);
                refreshFullmodeStatusFile(s);
                logLine(s, "暂停中保存完整快照与Excel");
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("保存快照失败: " + e.getMessage(), e);
            }
            out.put("accepted", true);
            out.put("note", "已保存完整快照与Excel(本次独立保存目录)");
            return out;
        }
        // 推进循环只在RUNNING时消费命令队列:READY/PAUSED下入队即死锁,须先恢复推进
        if ("pause".equals(kind) && "PAUSED".equals(s.phase)) {
            out.put("accepted", true);
            out.put("note", "已处于暂停");
            return out;
        }
        if ("resume".equals(kind)) {
            return fullmodeRun(projectId);
        }
        if ("stop".equals(kind) && ("READY".equals(s.phase) || "PAUSED".equals(s.phase))) {
            // 未推进/暂停态没有推进循环消费命令队列:旧实现先自动 run 恢复推进、再靠 normal_stop
            // 等物理停转,断油闭锁时该命令必被拒 → 会话永久卡在「结束计算」。
            // 结束计算按合同直接终止推进并收尾保存,不碰发动机状态机(要物理停车请点「正常停车」)。
            final String from = s.phase;
            s.message = "正在结束计算(保存已算历程)";
            writeFullmodeIndex(s);
            fmExecutor.submit(() -> {
                terminateFullmode(s, "结束计算:终止推进(" + from + "态直接收尾)");
                finalizeFullmode(s, "结束计算;保存已算历程");
            });
            log.info("全模式{}态收到结束计算,直接终止并收尾: runId={}", from, s.runId);
            out.put("accepted", true);
            out.put("note", "已终止推进;正在保存并收尾");
            return out;
        }
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("kind", kind);
        if (value != null) cmd.put("value", value);
        fmCommands.add(cmd);
        log.info("全模式命令入队: runId={} kind={} value={} 队列深度={}", s.runId, kind, value, fmCommands.size());
        out.put("accepted", true);
        out.put("note", "PAUSED".equals(s.phase) ? "命令已入队;恢复推进后块间生效" : "命令已入队;推进块间生效");
        return out;
    }

    /** 关闭会话:释放全局计算通道的清理动作,不受项目隔离与发起人限制(同AfoService.close口径),
     *  任何登录用户都可关闭。运行中仍须先结束计算。 */
    public Map<String, Object> fullmodeClose(String projectId) throws IOException {
        FullmodeSession s = fmSession;
        if (s == null) {
            throw new IllegalStateException("无活动全模式会话;请先发起准备");
        }
        if ("RUNNING".equals(s.phase)) throw new IllegalStateException("运行中不能关闭;先结束计算");
        if (s.cpp) {
            try {
                Map<String, Object> cmd = new LinkedHashMap<>();
                cmd.put("kind", "close");
                cmd.put("action", "close");
                writeCppInboxCommand(s, cmd);
            } catch (Exception e) {
                log.warn("C++ fullmode close命令写入失败(仍关闭Java会话): {}", e.getMessage());
            }
        } else if (s.engine != null) {
            try {
                fevalFullmode(s, "close", null);
            } catch (Exception e) {
                log.warn("fullmode close失败(仍关闭引擎)", e);
            }
        }
        s.phase = "CLOSED";
        s.message = "会话已关闭";
        closeEngine(s.engine);
        s.engine = null;
        writeFullmodeIndex(s);
        synchronized (fmLock) {
            if (fmSession == s) fmSession = null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("closed", true);
        return out;
    }

    public List<Map<String, Object>> fullmodeSessions(String projectId) throws IOException {
        return listMeta(store.testbenchSessionDir(projectId), "fm-");
    }

    /** 单条历史结果(适配器result动作产物adapter/fm-result-result.json;旧result.json兜底)。 */
    public Map<String, Object> fullmodeResult(String projectId, String runId) throws IOException {
        File work = store.testbenchWorkDir(projectId, runId);
        File f = new File(work, "adapter/fm-result-result.json");
        if (!f.isFile()) f = new File(work, "result.json");
        if (!f.isFile()) return null;
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(f, Map.class);
    }

    public File fullmodeExcel(String projectId, String runId) throws IOException {
        return findExcelRecursive(store.testbenchWorkDir(projectId, runId));
    }

    /** 从快照恢复会话(效果image166~169):snapshotFile为会话目录内绝对路径;无活动会话时新建后恢复。 */
    public Map<String, Object> fullmodeRestore(String projectId, String runId) throws IOException {
        synchronized (fmLock) {
            FullmodeSession cur = fmSession;
            if (cur != null && !isTerminal(cur.phase)) {
                throw new IllegalStateException("已有全模式会话在" + cur.phase + "(runId=" + cur.runId
                        + ",由用户[" + cur.initiatorUser + "]在项目[" + cur.projectId + "]发起),请先等待其结束并关闭");
            }
            File snap = findFileRecursive(store.testbenchWorkDir(projectId, runId), "snapshot.mat");
            boolean cppSnapshot = false;
            if (snap == null) {
                // C++ 引擎会话的快照是 fullmode_snapshot.json(+.bin);MATLAB 会话是 snapshot.mat
                snap = findFileRecursive(store.testbenchWorkDir(projectId, runId), "fullmode_snapshot.json");
                cppSnapshot = snap != null;
            }
            if (snap == null) throw new IOException("该记录未找到快照文件(snapshot.mat 或 fullmode_snapshot.json)");
            Map<String, Object> cfg = listMeta(store.testbenchSessionDir(projectId), "fm-").stream()
                    .filter(m -> runId.equals(String.valueOf(m.get("runId")))).findFirst()
                    .map(m -> (Map<String, Object>) m.get("config")).orElse(new LinkedHashMap<>());
            Map<String, Object> prep = fullmodePrepare(projectId, cfg);
            FullmodeSession s = fmSession;
            if (s == null) throw new IOException("恢复会话创建失败");
            if (cppSnapshot && !s.cpp) {
                throw new IOException("该记录为C++引擎快照(fullmode_snapshot.json);当前dmg-cpp引擎不可用,无法恢复");
            }
            if (!cppSnapshot && s.cpp) {
                throw new IOException("该记录为MATLAB快照(snapshot.mat);C++引擎无法读取MATLAB快照,请在MATLAB环境恢复");
            }
            final boolean cppRestore = cppSnapshot;
            final File snapFile = snap;
            s.phase = "PREPARING";
            s.message = "恢复快照: " + snapFile.getName();
            writeFullmodeIndex(s);
            fmExecutor.submit(() -> {
                try {
                    if (cppRestore) {
                        cppFullmodeRestore(s, snapFile);
                    } else {
                        Map<String, Object> restoreCmd = new LinkedHashMap<>();
                        restoreCmd.put("snapshotFile", snapFile.getAbsolutePath().replace('\\', '/'));
                        fevalFullmode(s, "restore", restoreCmd);
                        refreshFullmodeStatusFile(s);
                    }
                    s.phase = "PAUSED";
                    s.message = "快照恢复完成;处于暂停态,可继续推进";
                    writeFullmodeIndex(s);
                    refreshFullmodeStatusFile(s);
                    logLine(s, "快照恢复完成: " + snapFile.getAbsolutePath());
                    writeFullmodeIndex(s);
                } catch (Exception e) {
                    log.error("fullmode恢复失败: {}", runId, e);
                    s.phase = "FAILED";
                    s.error = "快照恢复失败: " + e.getMessage();
                    s.finishedAt = System.currentTimeMillis();
                    writeFullmodeIndex(s);
                }
            });
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("runId", prep.get("runId"));
            out.put("phase", s.phase);
            return out;
        }
    }

    /** 在目录树中递归查找指定文件名(取修改时间最新的一个);找不到返回null。 */
    private File findFileRecursive(File dir, String name) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] list = dir.listFiles();
        if (list == null) return null;
        File best = null;
        for (File f : list) {
            if (f.isDirectory()) {
                File hit = findFileRecursive(f, name);
                if (hit != null && (best == null || hit.lastModified() > best.lastModified())) best = hit;
            } else if (name.equalsIgnoreCase(f.getName()) && (best == null || f.lastModified() > best.lastModified())) {
                best = f;
            }
        }
        return best;
    }

    private FullmodeSession requireFullmode(String projectId) throws IOException {
        FullmodeSession s = fmSession;
        if (s == null || (projectId != null && !projectId.equals(s.projectId))) {
            throw new IllegalStateException("无活动全模式会话;请先发起准备");
        }
        return s;
    }

    /** 操作权限:仅会话发起人或管理员可执行 run/command/close(与AfoService同口径)。
     *  发起人未记录(旧版本会话)时放行,避免把自己锁死。 */
    private void checkFullmodeOperator(FullmodeSession s) {
        if (s == null || s.initiatorUser == null || s.initiatorUser.isEmpty()) return;
        if (AuthUtil.isAdmin()) return;
        String cur = AuthUtil.getCurrentUsername();
        if (!s.initiatorUser.equals(cur)) {
            throw new IllegalStateException("该会话由用户[" + s.initiatorUser + "]发起,仅发起人或管理员可操作");
        }
    }

    /** prepare动作:启动专用引擎→prepare(user)→begin。 */
    private void fullmodeExec(FullmodeSession s, String action, Map<String, Object> extra) {
        if (s.cpp) {
            fullmodeExecCpp(s);
            return;
        }
        try {
            File progCopy = ensureProgramSource(s.projectId);
            s.programDir = progCopy.getAbsolutePath();
            writeFullmodeAdapter(new File(s.adapterDir), progCopy);
            MatlabEngine eng = MatlabEngine.startMatlab();
            s.engine = eng;
            try {
                eng.feval(0, "eval", "feature('DefaultCharacterSet', 'GBK')");
            } catch (Exception ce) {
                log.warn("fullmode引擎字符集设置失败(沿用默认)", ce);
            }
            logLine(s, "MATLAB引擎已启动;准备运行资产(校验身份/初始化模型)");
            // 适配器prepare分支内部已连续执行 prepare+begin(会话lifecycle=running);
            // 这里再单独发begin会走otherwise分支重复触发"只有prepared会话可以begin"断言
            fevalFullmode(s, "prepare", null);
            logLine(s, "全模式会话已就绪(prepare+begin)");
            s.phase = "READY";
            s.message = "准备完成;可开始运行";
            writeFullmodeIndex(s);
        } catch (Exception e) {
            log.error("fullmode准备失败: {}", s.runId, e);
            s.phase = "FAILED";
            s.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            s.message = "准备失败";
            closeEngine(s.engine);
            s.engine = null;
            writeFullmodeIndex(s);
        }
    }

    /** DataModelGov-cpp 全模式准备：dmg-server 拉起长驻 worker，Java 侧只读 adapter/status.json。 */
    private void fullmodeExecCpp(FullmodeSession s) {
        try {
            File cRuntime = cppCRuntimeDir(s.projectId); // GTESS 从 C_runtime 加载 Turboshaft-TS.mdl/MAP
            s.programDir = cRuntime.getAbsolutePath();
            Map<String, Object> cfg = new LinkedHashMap<>();
            if (s.config != null) cfg.putAll(s.config);
            cfg.put("sessionId", s.runId);
            cfg.put("workDirectory", s.outputDir.replace('\\', '/'));
            cfg.put("runtimeDirectory", cRuntime.getAbsolutePath().replace('\\', '/'));
            String lib = dmgCppServer.gtessMainLibrary();
            if (lib != null && !lib.isEmpty()) cfg.put("gtessLibraryPath", lib.replace('\\', '/'));
            dmgCppClient.prepareFullmode(s.runId, s.outputDir, cfg);
            s.phase = "READY";
            s.message = "C++全模式会话已就绪";
            logLine(s, "C++全模式会话已就绪");
            writeFullmodeIndex(s);
        } catch (Exception e) {
            log.error("fullmode C++ 准备失败: {}", s.runId, e);
            s.phase = "FAILED";
            s.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            s.message = "准备失败";
            writeFullmodeIndex(s);
        }
    }

    /** 向 C++ 全模式 worker 的 inbox 写命令（worker 每 25ms 轮询）。 */
    private void writeCppInboxCommand(FullmodeSession s, Map<String, Object> cmd) throws IOException {
        File inbox = new File(new File(s.adapterDir).getParentFile(), "inbox");
        if (!inbox.exists() && !inbox.mkdirs()) throw new IOException("无法创建inbox目录: " + inbox);
        Map<String, Object> c = new LinkedHashMap<>(cmd);
        if (!c.containsKey("requestId")) c.put("requestId", "dm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        String id = String.valueOf(c.get("requestId"));
        File tmp = new File(inbox, id + ".json.tmp");
        File target = new File(inbox, id + ".json");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
        Files.write(tmp.toPath(), om.writeValueAsBytes(c));
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** C++ 全模式快照恢复:inbox 下发 restore 命令(worker 先关闭预置会话再从 fullmode_snapshot.json 恢复),
     *  轮询 processed_commands 回执与 adapter/status.json,恢复完成后会话处于 paused 态。 */
    private void cppFullmodeRestore(FullmodeSession s, File snapshotJson) throws Exception {
        Map<String, Object> cmd = new LinkedHashMap<>();
        String requestId = "fm_restore_" + System.currentTimeMillis();
        cmd.put("kind", "restore");
        cmd.put("requestId", requestId);
        cmd.put("snapshotFile", snapshotJson.getAbsolutePath().replace('\\', '/'));
        Map<String, Object> override = new LinkedHashMap<>();
        if (s.programDir != null && !s.programDir.isEmpty()) {
            override.put("runtimeDirectory", s.programDir.replace('\\', '/'));
        }
        String lib = dmgCppServer.gtessMainLibrary();
        if (lib != null && !lib.isEmpty()) override.put("gtessLibraryPath", lib.replace('\\', '/'));
        if (!override.isEmpty()) cmd.put("locationOverride", override);
        writeCppInboxCommand(s, cmd);
        logLine(s, "已下发C++快照恢复命令: " + snapshotJson.getAbsolutePath());
        // 轮询回执(120s超时):回执 error 直接失败;成功后再确认 status.json 进入 paused
        File doneDir = new File(new File(s.adapterDir).getParentFile(), "processed_commands");
        File receipt = new File(doneDir, requestId + ".json.receipt.json");
        File statusFile = new File(s.adapterDir, "status.json");
        long deadline = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < deadline) {
            if (receipt.isFile()) {
                Map<String, Object> r = new com.fasterxml.jackson.databind.ObjectMapper().readValue(receipt, Map.class);
                if ("error".equals(String.valueOf(r.get("state")))) {
                    throw new IOException("C++快照恢复失败: " + r.get("error"));
                }
                if (statusFile.isFile()) {
                    Map<String, Object> st = new com.fasterxml.jackson.databind.ObjectMapper().readValue(statusFile, Map.class);
                    if ("paused".equalsIgnoreCase(String.valueOf(st.get("lifecycle")))) {
                        logLine(s, "C++快照恢复完成;会话处于暂停态");
                        return;
                    }
                }
            }
            Thread.sleep(500L);
        }
        throw new IOException("C++快照恢复超时(120s): 未收到回执或会话未进入paused态");
    }

    /** feval一个fullmode动作:写action配置→适配器→读取JSON结果。 */
    @SuppressWarnings("unchecked")
    private <T> T fevalFullmode(FullmodeSession s, String action, Map<String, Object> cmd) throws Exception {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("action", action);
        call.put("programDir", s.programDir.replace('\\', '/'));
        call.put("outputDir", s.outputDir.replace('\\', '/'));
        call.put("cfg", s.config == null ? new LinkedHashMap<>() : s.config);
        if (cmd != null) call.put("cmd", cmd);
        String resultFile = new File(s.adapterDir, "fm-" + action + "-result.json").getAbsolutePath().replace('\\', '/');
        call.put("resultFile", resultFile);
        File cf = new File(s.adapterDir, "fm-" + action + "-config.json");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
        Files.write(cf.toPath(), om.writeValueAsBytes(call));
        MatlabEngine eng = s.engine;
        eng.feval(0, "cd", s.adapterDir);
        eng.feval(0, "dmg_fullmode_task", cf.getAbsolutePath());
        File rf = new File(resultFile);
        if (!rf.isFile()) return null;
        Object parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(rf, Object.class);
        if ("status".equals(action) && parsed instanceof Map) {
            writeStatusFile(s, (Map<String, Object>) parsed);
        }
        return (T) parsed;
    }

    /** status.json原子写(适配器目录;前端轮询只读文件)。 */
    private void writeStatusFile(FullmodeSession s, Map<String, Object> st) {
        try {
            File tmp = new File(s.adapterDir, "status.json.tmp");
            File dst = new File(s.adapterDir, "status.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(tmp.toPath(), om.writeValueAsBytes(st));
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.debug("status.json写入失败", e);
        }
    }

    private void refreshFullmodeStatusFile(FullmodeSession s) {
        try {
            if (s.engine != null) {
                Map<String, Object> st = fevalFullmode(s, "status", null);
                if (st != null) writeStatusFile(s, st);
            }
        } catch (Exception ignore) { }
    }

    private void writeFullmodeIndex(FullmodeSession s) {
        Map<String, Object> idx = new LinkedHashMap<>();
        idx.put("runId", s.runId);
        idx.put("projectId", s.projectId);
        idx.put("engineId", s.engineId);
        idx.put("initiatorUser", s.initiatorUser);
        idx.put("phase", s.phase);
        idx.put("message", s.message);
        idx.put("error", s.error);
        idx.put("createdAt", s.createdAt);
        idx.put("finishedAt", s.finishedAt);
        idx.put("config", s.config);
        idx.put("outputDir", s.outputDir);
        idx.put("kind", "fullmode");
        idx.put("hasExcel", findExcelRecursive(new File(s.outputDir == null ? "" : s.outputDir)) != null);
        try {
            File metaDir = store.testbenchSessionDir(s.projectId);
            if (!metaDir.exists() && !metaDir.mkdirs()) throw new IOException("无法创建元数据目录: " + metaDir);
            // 一次序列化同时用于本地落盘与 IginX 行 archiveJson,保证两处内容完全一致
            String archiveJson = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(idx);
            Files.write(store.testbenchSessionFile(s.projectId, s.runId).toPath(),
                    archiveJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            // 试车台记录清单(IginX)同步,失败仅告警
            testbenchRecordService.upsertFromIndex(s.projectId, idx, archiveJson);
        } catch (Exception e) {
            log.warn("fullmode元数据写入失败", e);
            try { testbenchRecordService.upsertFromIndex(s.projectId, idx); } catch (Exception ignore) { }
        }
    }

    /* ================= 一次性任务(F-09设计点/F-10起动停车) ================= */

    public Map<String, Object> runTask(String projectId, String kind, Map<String, Object> cfg) throws IOException {
        if (!"design_point".equals(kind) && !"startstop".equals(kind)) {
            throw new IllegalArgumentException("未知试车台任务类型: " + kind);
        }
        String taskId = ("design_point".equals(kind) ? "DP-" : "SS-")
                + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        File workDir = store.testbenchWorkDir(projectId, taskId);
        File adapterDir = new File(workDir, "adapter");
        if (!adapterDir.exists() && !adapterDir.mkdirs()) throw new IOException("无法创建适配器目录");
        TaskRun r = new TaskRun();
        r.projectId = projectId;
        r.taskId = taskId;
        r.kind = kind;
        r.cpp = isDmgCppActive();
        // 任务目录:合同由程序 local_prepare/sht_startstop_modeling_task('prepare') 自建
        r.taskDirectory = workDir.getAbsolutePath();
        r.adapterDir = adapterDir.getAbsolutePath();
        r.createdAt = System.currentTimeMillis();
        // 合同必需字段的缺省值(前端未提供时)
        cfg.putIfAbsent("modelMode", 0);
        cfg.putIfAbsent("engineId", "ENGINE-001");
        cfg.putIfAbsent("taskId", taskId.replaceAll("[^A-Za-z0-9_-]", "_"));
        if ("startstop".equals(kind)) {
            Object stages = cfg.get("requestedStages");
            List<String> chain;
            if (!(stages instanceof List) || ((List<?>) stages).isEmpty()) {
                chain = new ArrayList<>();
                chain.add("maps"); chain.add("design"); chain.add("matrix");
                chain.add("physics"); chain.add("continuous"); chain.add("thermal");
                cfg.put("requestedStages", chain);
            } else {
                chain = new ArrayList<>();
                for (Object o : (List<?>) stages) chain.add(String.valueOf(o));
            }
            // 六部件设计解(design)为合同级显式来源:必须选定已完成的设计点任务,
            // 其设计状态产物才存在——C++引擎在solve阶段写 task/MiddleData/design_state.json,
            // MATLAB引擎在commit阶段写 task/MiddleData/design_state.mat;两种引擎产物均接受,
            // 单引擎cpp模式不再因写死.mat而误报。
            // 模型/DLL目录同时指向该设计点的候选目录(与官方SimpleTest链一致)。
            Object dpObj = cfg.remove("designTaskId");
            if (chain.contains("design")) {
                String dpId = dpObj == null ? "" : String.valueOf(dpObj).trim();
                if (dpId.isEmpty()) {
                    throw new IllegalArgumentException(
                            "阶段链含design(设计解):必须先完成设计点求解并提交(commit),再选择该设计点任务作为来源;或去掉design阶段");
                }
                TaskRun dp = requireTask(projectId, dpId);
                if (!"design_point".equals(dp.kind)) {
                    throw new IllegalArgumentException("所选任务 " + dpId + " 不是设计点任务");
                }
                if ("RUNNING".equals(dp.phase) || "PREPARING".equals(dp.phase)) {
                    throw new IllegalArgumentException("设计点任务 " + dpId + " 仍在执行中,请等待完成后重试");
                }
                File dpWork = store.testbenchWorkDir(projectId, dpId);
                File middleData = new File(dpWork, "task" + File.separator + "MiddleData");
                // C++引擎设计点任务在solve阶段写 design_state.json(design_point.cpp),
                // MATLAB引擎在commit阶段写 design_state.mat(sht_design_point_task.m)。
                // 分别探测两种产物,命中哪个就用哪个作为设计状态来源,保持双引擎通用。
                File stateFile = new File(middleData, "design_state.json");
                if (!stateFile.isFile()) {
                    stateFile = new File(middleData, "design_state.mat");
                }
                if (!stateFile.isFile()) {
                    String hint = isCppEngine()
                            ? "缺少 MiddleData/design_state.json(C++设计点求解产物)——请先在该设计点任务页完成求解(solve)"
                            : "缺少 MiddleData/design_state.mat——请先在该设计点任务页完成\"提交设计(commit)\"(仅求解未提交不产出设计状态)";
                    throw new IllegalArgumentException("设计点任务 " + dpId + " " + hint);
                }
                // 候选目录:优先取设计点 result.json 里的 candidateDirectory
                String candDir = null;
                try {
                    File rf = new File(dp.adapterDir == null ? new File(dpWork, "adapter") : new File(dp.adapterDir), "task-result.json");
                    if (rf.isFile()) {
                        Map<?, ?> res = new com.fasterxml.jackson.databind.ObjectMapper()
                                .readValue(com.tsinghua.matlab.MatlabCharset.read(rf.toPath()), Map.class);
                        Object cd = res == null ? null : res.get("candidateDirectory");
                        if (cd != null && new File(String.valueOf(cd)).isDirectory()) candDir = String.valueOf(cd);
                    }
                } catch (Exception ignore) { }
                if (candDir == null) {
                    File guess = new File(dpWork, "task" + File.separator + "candidate");
                    if (guess.isDirectory()) candDir = guess.getAbsolutePath();
                }
                if (candDir == null) {
                    throw new IllegalArgumentException("无法定位设计点任务 " + dpId + " 的候选目录(candidate);请确认该任务已完成求解");
                }
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("modelDirectory", candDir.replace('\\', '/'));
                source.put("dllDirectory", candDir.replace('\\', '/'));
                Object mf = dp.config == null ? null : dp.config.get("modelFile");
                if (mf != null && !String.valueOf(mf).isEmpty()) source.put("modelFile", String.valueOf(mf));
                Object mm = dp.config == null ? null : dp.config.get("modelMode");
                if (mm != null) cfg.put("modelMode", mm); // 与设计点保持一致(V1/V2 MDL)
                source.put("designStateFile", stateFile.getAbsolutePath().replace('\\', '/'));
                cfg.put("source", source);
                // 保留工作流血缘:仿真记录按工作流归并(设计点校核并入起动停工作流行,不单列)
                cfg.put("designTaskId", dpId);
            }
        }
        r.config = cfg;
        r.message = "任务排队中";
        taskRuns.put(taskId, r);
        writeTaskIndex(r);
        taskExecutor().submit(() -> taskExec(r));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("phase", r.phase);
        return out;
    }

    /** 起动停车模型包保存(F-10 savepackage): 导出完整包到<workdir>/files/model/,并登记模型成果。 */
    /** 保存模型包(异步受理):MATLAB引擎启动+导出约1-3分钟,HTTP立即返回,前端经 /tasks/{id}/status 轮询进度。 */
    public Map<String, Object> startstopSavePackage(String projectId, String taskId, String packageName) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        if (!"startstop".equals(r.kind)) throw new IllegalStateException("仅起动停车任务支持保存模型包");
        synchronized (r) {
            if (!"ENDED".equals(r.phase)) {
                throw new IllegalStateException("校核执行完成后才能保存模型包(当前:" + r.phase + ")");
            }
            if ("RUNNING".equals(r.phase)) throw new IllegalStateException("保存正在进行中,请稍候");
            r.phase = "RUNNING";
            r.error = null;
            r.message = (r.cpp || isCppEngine())
                    ? "保存模型包: 正在启动C++引擎..."
                    : "保存模型包: 正在启动MATLAB引擎...";
            r.finishedAt = null;
        }
        final String pkgName = packageName;
        taskExecutor().submit(() -> {
            try {
                doSavePackageWork(projectId, r, pkgName);
            } catch (Exception e) {
                log.error("保存起停模型包失败: {}", taskId, e);
                r.phase = "FAILED";
                r.error = "保存模型包失败: " + e.getMessage();
                r.message = r.error;
                r.finishedAt = System.currentTimeMillis();
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("phase", "RUNNING");
        out.put("note", (r.cpp || isCppEngine())
                ? "保存已受理;C++引擎汇总阶段产物,请轮询任务状态"
                : "保存已受理;MATLAB引擎启动与导出约需1-3分钟,请轮询任务状态");
        return out;
    }

    /** 保存包执行体(后台线程):C++ 走 dmg-server F-10/savepackage;MATLAB 走适配器;两者都登记模型成果。 */
    private void doSavePackageWork(String projectId, TaskRun r, String packageName) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        MatlabEngine eng = null;
        try {
            // 单引擎语义:cpp 模式(或该任务本身由 dmg-cpp 执行)只走 C++ 的 savepackage,
            // 绝不启动 MATLAB/回退 MATLAB;否则目标机零 MATLAB 时保存必然失败,
            // store.saveModel 不会执行,模型成果页永远显示"暂无模型成果"。
            if (r.cpp || isCppEngine()) {
                doSavePackageCpp(projectId, r, packageName);
                return;
            }
            File progCopy = ensureProgramSource(projectId);
            eng = MatlabEngine.startMatlab();
            r.message = "保存模型包: 引擎已启动,写入适配器...";
            try {
                eng.feval(0, "eval", "feature('DefaultCharacterSet', 'GBK')");
            } catch (Exception ignore) { }
            writeStartStopAdapter(new File(r.adapterDir), progCopy);
            // 保存目标:<workdir>/files/model/SSPackage-<taskId>-<ts>(合同要求目标不存在,不覆盖历史包)
            File modelDir = fileLibraryModelDir(projectId);
            String destName = "SSPackage-" + r.taskId + "-" + System.currentTimeMillis();
            File dest = new File(modelDir, destName);
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("action", "savepackage");
            call.put("programDir", progCopy.getAbsolutePath().replace(File.separatorChar, '/'));
            call.put("taskDirectory", r.taskDirectory.replace(File.separatorChar, '/'));
            call.put("destination", dest.getAbsolutePath().replace(File.separatorChar, '/'));
            File saveResult = new File(r.adapterDir, "savepackage-result.json");
            call.put("resultFile", saveResult.getAbsolutePath().replace(File.separatorChar, '/'));
            File cf = new File(r.adapterDir, "savepackage-config.json");
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
            Files.write(cf.toPath(), om.writeValueAsBytes(call));
            eng.feval(0, "cd", r.adapterDir);
            r.message = "保存模型包: 正在导出MDL/DLL/MAP与交付文件...";
            eng.feval(0, "dmg_startstop_task", cf.getAbsolutePath());
            if (saveResult.isFile()) {
                Map<String, Object> saved = new com.fasterxml.jackson.databind.ObjectMapper().readValue(saveResult, Map.class);
                out.put("saved", saved);
            }
            out.put("destination", dest.getAbsolutePath());
            // 登记模型成果(公开起停模型包:实际地图、MDL、DLL/头文件、设计种子和热配置)
            EngineModels.ModelAsset m = new EngineModels.ModelAsset();
            m.setProjectId(projectId);
            m.setTaskId(r.taskId);
            m.setName(packageName != null && !packageName.isEmpty() ? packageName : "起停模型包-" + r.taskId);
            m.setSourceBusiness("起动停车建模");
            m.setStage("模型包");
            m.setRoute("—");
            try {
                EngineModels.EngineProject p = store.getProject(projectId);
                if (p != null) m.setEngineId(p.getEngineId());
            } catch (Exception ignore) { }
            r.message = "保存模型包: 登记模型成果...";
            store.saveModel(m);
            out.put("modelAssetId", m.getId());
            out.put("modelName", m.getName());
            // 落盘到task-result.json:保存完成后 /tasks/{id}/status 的result字段可直接看到目标路径与成果ID
            Files.write(new File(r.adapterDir, "task-result.json").toPath(),
                    com.tsinghua.matlab.MatlabCharset.bytes(
                            new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(out)));
            r.phase = "ENDED";
            r.message = "模型包已保存: " + dest.getAbsolutePath();
            r.finishedAt = System.currentTimeMillis();
            log.info("起停模型包保存完成: task={} dest={}", r.taskId, dest.getAbsolutePath());
        } catch (Exception e) {
            throw new IOException("保存模型包失败: " + e.getMessage(), e);
        } finally {
            closeEngine(eng);
        }
    }

    /** C++ 单引擎:提交 F-10/savepackage 汇总阶段产物为起停模型包,再登记模型成果(零 MATLAB)。
     *  C++ 侧 StartStopService::execute("savepackage") 产出 modeling_summary.xlsx / modeling_package.json;
     *  汇总工作簿作为 deliveryWorkbookFile 交给 store.saveModel,与 MATLAB 分支共用同一入口,
     *  本地 models/*.json 与 IginX 清单行同步写入,模型成果页立即可见、可下载、可参与预测。 */
    private void doSavePackageCpp(String projectId, TaskRun r, String packageName) throws IOException {
        if (dmgCppClient == null) {
            throw new IOException("engine.mode=cpp 但 dmg-cpp 客户端未就绪(单引擎模式,不回退 MATLAB)");
        }
        File modelDir = fileLibraryModelDir(projectId);
        File dest = new File(modelDir, "SSPackage-" + r.taskId + "-" + System.currentTimeMillis());
        Map<String, Object> cfg = new LinkedHashMap<>();
        if (r.config != null) cfg.putAll(r.config);
        // 与 runTaskViaDmgCpp 同源:C++ F-10 的阶段产物在 <workdir>/task/report_outputs 下,
        // savepackage 正是按该目录汇总 modeling_summary.xlsx。
        cfg.put("taskDirectory", new File(r.taskDirectory, "task").getAbsolutePath().replace('\\', '/'));
        cfg.put("destinationDirectory", dest.getAbsolutePath().replace('\\', '/'));
        r.message = "保存模型包: 正在向 dmg-cpp 提交 savepackage...";
        Map<String, Object> submitted = dmgCppClient.submitTask("F-10", "savepackage", r.taskDirectory, cfg);
        String jobId = submitted.get("jobId") == null ? null : String.valueOf(submitted.get("jobId"));
        if (jobId == null || jobId.isEmpty()) throw new IOException("dmg-cpp 未返回 jobId");
        r.message = "保存模型包: 正在汇总阶段产物...";
        Map<String, Object> last = dmgCppClient.waitTask(jobId, 10 * 60 * 1000L);
        String status = last == null ? "" : String.valueOf(last.get("status"));
        Map<String, Object> saved = dmgCppClient.taskResult(jobId);
        if (saved == null) saved = new LinkedHashMap<>();
        if ("FAILED".equalsIgnoreCase(status)
                || "failed".equalsIgnoreCase(String.valueOf(saved.get("status")))) {
            throw new IOException("C++ savepackage 失败: " + saved);
        }
        String summary = saved.get("summaryExcel") == null ? null : String.valueOf(saved.get("summaryExcel"));
        if (summary == null || !new File(summary).isFile()) {
            File guess = new File(dest, "modeling_summary.xlsx");
            summary = guess.isFile() ? guess.getAbsolutePath() : null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", saved);
        out.put("destination", dest.getAbsolutePath());
        out.put("engine", "cpp");
        EngineModels.ModelAsset m = new EngineModels.ModelAsset();
        m.setProjectId(projectId);
        m.setTaskId(r.taskId);
        m.setName(packageName != null && !packageName.isEmpty() ? packageName : "起停模型包-" + r.taskId);
        m.setSourceBusiness("起动停车建模");
        m.setStage("模型包");
        m.setRoute("—");
        m.setDeliveryWorkbookFile(summary);
        m.setResultStatus("已交付");
        try {
            EngineModels.EngineProject p = store.getProject(projectId);
            if (p != null) m.setEngineId(p.getEngineId());
        } catch (Exception ignore) { }
        r.message = "保存模型包: 登记模型成果...";
        store.saveModel(m); // 本地 models/*.json + IginX 清单同步(模型成果页即由此查询)
        out.put("modelAssetId", m.getId());
        out.put("modelName", m.getName());
        // 落盘到 task-result.json: /tasks/{id}/status 的 result 字段可直接看到目标路径与成果ID
        Files.write(new File(r.adapterDir, "task-result.json").toPath(),
                new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(out));
        r.phase = "ENDED";
        r.message = "模型包已保存: " + dest.getAbsolutePath();
        r.finishedAt = System.currentTimeMillis();
        log.info("起停模型包保存完成(C++): task={} dest={} model={}", r.taskId, dest.getAbsolutePath(), m.getId());
    }

    /** 文件库模型类目录(<workdir>/files/model)。 */
    private File fileLibraryModelDir(String projectId) throws IOException {
        EngineModels.EngineProject p = store.getProject(projectId);
        if (p == null || p.getWorkdir() == null || p.getWorkdir().isEmpty()) {
            throw new IOException("项目不存在或工作目录未配置: " + projectId);
        }
        return new File(new File(p.getWorkdir()), "files/model");
    }

    /** design_point提交(commit需solve候选验证通过)。 */
    public Map<String, Object> commitDesignPoint(String projectId, String taskId) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        if (!"design_point".equals(r.kind)) throw new IllegalStateException("仅设计点任务支持commit");
        if (!"ENDED".equals(r.phase)) throw new IllegalStateException("任务尚未完成,不能commit");
        r.phase = "RUNNING";
        r.message = "提交设计(时间备份后写原选定MDL)";
        writeTaskIndex(r);
        taskExecutor().submit(() -> designPointCommit(r));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", true);
        return out;
    }

    public Map<String, Object> taskStatus(String projectId, String taskId) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", r.taskId);
        out.put("kind", r.kind);
        out.put("phase", r.phase);
        out.put("message", r.message);
        out.put("error", r.error);
        out.put("config", r.config);
        File rf = new File(r.adapterDir, "task-result.json");
        if (rf.exists()) {
            try {
                out.put("result", new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(com.tsinghua.matlab.MatlabCharset.read(rf.toPath()), Object.class));
            } catch (Exception ignore) { }
        }
        // MATLAB 运行日志尾部(前端校核执行页显示):内存环形缓冲优先,空则兜底读落盘日志
        String tail = r.logTail(150);
        if (tail == null || tail.isEmpty()) {
            File lf = new File(r.adapterDir, "task-run.log");
            if (lf.isFile()) tail = tailFileLines(lf, 150);
        }
        out.put("logTail", tail == null ? "" : tail);
        out.put("stopRequested", r.stopRequested);
        return out;
    }

    /** 安全停止请求(效果07-20):阶段完成后协同中断;cancel=true撤销请求。
     *  Java内存标志只影响等待循环,传不进MATLAB——真正生效的是文件通道:
     *  写 <taskDirectory>/stop_requested,适配器在每个阶段开始前检查,发现则置status='stopped'退出。 */
    public Map<String, Object> requestTaskStop(String projectId, String taskId, boolean cancel) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        r.stopRequested = !cancel;
        if (r.cpp && r.cppJobId != null && !cancel) {
            try {
                dmgCppClient.taskStop(r.cppJobId);
                r.appendLog("[java] 已向 dmg-cpp 任务发送停止请求: " + r.cppJobId);
            } catch (Exception e) {
                throw new IOException("dmg-cpp 停止请求失败: " + e.getMessage(), e);
            }
        }
        // 文件通道:M-file适配器按阶段轮询该标志(写入/删除即生效,无需引擎调用)
        if (r.taskDirectory != null && !r.taskDirectory.isEmpty()) {
            File flag = new File(r.taskDirectory, "stop_requested");
            if (cancel) {
                flag.delete();
            } else if (!flag.exists() && !flag.createNewFile()) {
                throw new IOException("无法写入停止标志文件: " + flag);
            }
        }
        r.appendLog(cancel ? "[java] 已取消安全停止请求,任务将继续执行"
                : "[java] 已请求安全停止:当前阶段完成后退出(不卸载DLL,不伪装成内部续跑)");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", r.taskId);
        out.put("stopRequested", r.stopRequested);
        return out;
    }

    /** 任务产物清单:相对taskDirectory的文件树(排除二进制中间物),供校核结果页读取真实阶段输出。 */
    public List<Map<String, Object>> taskArtifacts(String projectId, String taskId) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        List<Map<String, Object>> out = new ArrayList<>();
        File root = new File(r.taskDirectory);
        if (!root.isDirectory()) return out;
        try (Stream<java.nio.file.Path> stream = Files.walk(root.toPath(), 6)) {
            stream.limit(4000).forEach(p -> {
                File f = p.toFile();
                String rel = root.toPath().relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty()) return;
                String name = f.getName();
                String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("path", rel);
                m.put("name", name);
                m.put("dir", f.isDirectory());
                m.put("size", f.isFile() ? f.length() : 0L);
                m.put("ext", ext);
                out.add(m);
            });
        } catch (Exception e) {
            log.warn("任务产物清单读取失败: {}", taskId, e);
        }
        return out;
    }

    /** 读取单个任务产物:text类返回内容,image类返回base64(供前端data URL渲染,规避img跨认证)。 */
    public Map<String, Object> taskArtifact(String projectId, String taskId, String rel) throws IOException {
        TaskRun r = requireTask(projectId, taskId);
        File root = new File(r.taskDirectory).getCanonicalFile();
        File f = new File(root, rel).getCanonicalFile();
        if (!f.getPath().startsWith(root.getPath())) throw new IllegalStateException("非法产物路径");
        if (!f.isFile()) throw new IllegalStateException("产物不存在: " + rel);
        String name = f.getName();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", rel.replace('\\', '/'));
        out.put("name", name);
        out.put("size", f.length());
        if (ext.equals("png") || ext.equals("jpg") || ext.equals("jpeg")) {
            out.put("kind", "image");
            out.put("contentType", ext.equals("png") ? "image/png" : "image/jpeg");
            out.put("base64", java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(f.toPath())));
        } else if (ext.equals("md") || ext.equals("csv") || ext.equals("txt") || ext.equals("log")
                || ext.equals("json") || ext.equals("map") || ext.equals("m")) {
            out.put("kind", "text");
            out.put("content", new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        } else {
            out.put("kind", "binary");
        }
        return out;
    }

    /** 读取日志文件最后 n 行(UTF-8;任务重启后内存缓冲为空时兜底)。 */
    private String tailFileLines(File f, int n) {
        try {
            java.util.Deque<String> dq = new java.util.ArrayDeque<>(n);
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (dq.size() >= n) dq.pollFirst();
                    dq.addLast(line);
                }
            }
            return String.join("\n", dq);
        } catch (Exception e) {
            return "";
        }
    }

    public List<Map<String, Object>> listTasks(String projectId) throws IOException {
        return listMeta(store.testbenchSessionDir(projectId), null);
    }

    private void taskExec(TaskRun r) {
        try {
            // isCppEngine 兜底:runTask 受理瞬间 dmg-server 尚未就绪时 r.cpp 可能为 false,
            // 引擎随后就绪,仍必须走 C++ 分支,否则会落到 dmg_designpoint_task/dmg_startstop_task
            // (MATLAB 专属适配器,cpp 模式必然失败)。
            if (r.cpp || isCppEngine()) {
                boolean dp = "design_point".equals(r.kind);
                Map<String, Object> res = runTaskViaDmgCpp(r, dp ? "F-09-3" : "F-10", dp ? "solve" : "run");
                r.phase = "ENDED";
                r.message = dp ? "C++设计点求解完成" : "C++起动停车任务完成";
                r.finishedAt = System.currentTimeMillis();
                return;
            }
            File progCopy = ensureProgramSource(r.projectId);
            boolean dp = "design_point".equals(r.kind);
            if (dp) writeDesignPointAdapter(new File(r.adapterDir), progCopy);
            else writeStartStopAdapter(new File(r.adapterDir), progCopy);
            Map<String, Object> res = runTaskViaRunner(r, dp ? "dmg_designpoint_task" : "dmg_startstop_task", dp ? "solve" : "run", null);
            if (!dp && r.stopRequested
                    && "stopped".equalsIgnoreCase(String.valueOf(res.get("status")))) {
                // MATLAB按文件通道在阶段间协同退出(效果07-20):已完成阶段与产物保留
                r.phase = "STOPPED";
                r.message = "已按请求在安全点停止;已完成阶段与产物保留";
            } else {
                r.phase = "ENDED";
                r.message = dp ? "设计点求解完成;可查看结果或commit" : "起动停车任务完成";
            }
            r.finishedAt = System.currentTimeMillis();
        } catch (java.util.concurrent.CancellationException e) {
            // 安全停止(效果07-20):阶段完成后协同中断;已保存产物保留,不伪装成内部续跑
            r.phase = "STOPPED";
            r.message = "已按请求在安全点停止;已完成阶段与产物保留";
            r.error = null;
            r.finishedAt = System.currentTimeMillis();
            log.info("试车台任务已安全停止: {}", r.taskId);
        } catch (Exception e) {
            log.error("试车台任务失败: {}", r.taskId, e);
            r.phase = "FAILED";
            r.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            r.message = "任务失败";
            r.finishedAt = System.currentTimeMillis();
        } finally {
            writeTaskIndex(r);
        }
    }

    private void designPointCommit(TaskRun r) {
        try {
            if (r.cpp || isCppEngine()) {
                // isCppEngine 兜底:服务重启后 requireTask 从元数据恢复的 TaskRun 不带 cpp 标志,
                // 不补判会让 cpp 模式的 commit 落到 MATLAB 适配器(dmg_designpoint_task 无 C++ 映射)。
                runTaskViaDmgCpp(r, "F-09-3", "commit");
                r.phase = "COMMITTED";
                r.message = "设计已提交(C++写入原选定MDL并复现)";
                r.finishedAt = System.currentTimeMillis();
                return;
            }
            File progCopy = ensureProgramSource(r.projectId);
            writeDesignPointAdapter(new File(r.adapterDir), progCopy);
            runTaskViaRunner(r, "dmg_designpoint_task", "commit", null);
            r.phase = "COMMITTED";
            r.message = "设计已提交(写入原选定MDL并复现)";
            r.finishedAt = System.currentTimeMillis();
        } catch (Exception e) {
            log.error("设计点commit失败: {}", r.taskId, e);
            r.phase = "ENDED"; // 保留solve结果
            r.error = e.getMessage();
            r.message = "commit失败:" + e.getMessage();
        } finally {
            writeTaskIndex(r);
        }
    }

    /** 经 MatlabFunctionRunner 执行任务:stdout 逐行落盘(adapterDir/task-run.log)+回调进内存环形缓冲。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> runTaskViaRunner(TaskRun r, String fn, String action, Map<String, Object> extra) throws Exception {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("action", action);
        call.put("programDir", ensureProgramSource(r.projectId).getAbsolutePath().replace('\\', '/'));
        call.put("taskDirectory", r.taskDirectory.replace('\\', '/'));
        call.put("cfg", r.config == null ? new LinkedHashMap<>() : r.config);
        if (extra != null) call.putAll(extra);
        String resultFile = new File(r.adapterDir, "task-result.json").getAbsolutePath().replace('\\', '/');
        call.put("resultFile", resultFile);
        File cf = new File(r.adapterDir, "task-config.json");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        om.configure(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
        Files.write(cf.toPath(), om.writeValueAsBytes(call));
        com.tsinghua.matlab.MatlabFunctionRunner runner = new com.tsinghua.matlab.MatlabFunctionRunner(
                new File(r.adapterDir), fn, new Object[]{cf.getAbsolutePath()},
                new File(r.adapterDir, "task-run.log"), requirePool(),
                new com.tsinghua.matlab.MatlabFunctionRunner.ProgressCancellationSink() {
                    @Override public void onProgress(String message) { r.appendLog(message); }
                    @Override public boolean isCancellationRequested() { return r.stopRequested; }
                });
        runner.run();
        File rf = new File(resultFile);
        return rf.isFile() ? new com.fasterxml.jackson.databind.ObjectMapper().readValue(rf, Map.class) : new LinkedHashMap<>();
    }

    /** 经 dmg-server /v1/tasks 执行 F-09/F-10；结果写回 adapter/task-result.json 保持前端合同不变。 */
    private Map<String, Object> runTaskViaDmgCpp(TaskRun r, String featureId, String action) throws Exception {
        Map<String, Object> cfg = new LinkedHashMap<>();
        if (r.config != null) cfg.putAll(r.config);
        // C++ F-09/F-10 合同:taskDirectory 由程序自建且必须不存在;Java 侧已为适配器建好 workDir,
        // 直接传它必报 "Design point task directory already exists"。与 MATLAB 适配器
        // (u.taskDirectory = fullfile(c.taskDirectory,'task')) 同源,下传 task 子目录。
        // solve 与 commit 均经本方法,取同一子目录,产物读写一致。
        File cppTaskDir = new File(r.taskDirectory, "task");
        cfg.put("taskDirectory", cppTaskDir.getAbsolutePath().replace('\\', '/'));
        File cppRuntime = cppCRuntimeDir(r.projectId);
        cfg.put("runtimeDirectory", cppRuntime.getAbsolutePath().replace('\\', '/'));
        // F-09/F-10 的 C++ 实现从 sourceDirectory 拼模型路径(solve 读 Turboshaft-TS.mdl,commit 回写原 MDL),
        // 与 MATLAB 路径的 resolve_c_root 语义对齐;缺它 C++ 会拿空目录拼出裸文件名报 Cannot open text file
        cfg.put("sourceDirectory", cppRuntime.getAbsolutePath().replace('\\', '/'));
        String lib = dmgCppServer.gtessMainLibrary();
        if (lib != null && !lib.isEmpty()) cfg.put("gtessLibraryPath", lib.replace('\\', '/'));
        Map<String, Object> submitted = dmgCppClient.submitTask(featureId, action, r.taskDirectory, cfg);
        String jobId = submitted.get("jobId") == null ? null : String.valueOf(submitted.get("jobId"));
        if (jobId == null || jobId.isEmpty()) throw new IllegalStateException("dmg-cpp 未返回 jobId");
        r.cppJobId = jobId;
        Map<String, Object> last = dmgCppClient.waitTask(jobId, 10 * 60 * 1000L);
        String status = last == null ? "" : String.valueOf(last.get("status"));
        Map<String, Object> result = dmgCppClient.taskResult(jobId);
        if (result == null) result = new LinkedHashMap<>();
        result.put("cppStatus", status);
        result.put("cppJobId", jobId);
        File rf = new File(r.adapterDir, "task-result.json");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        Files.write(rf.toPath(), om.writeValueAsBytes(result));
        if ("FAILED".equalsIgnoreCase(status)) throw new IllegalStateException("C++任务失败: " + result);
        return result;
    }

    private TaskRun requireTask(String projectId, String taskId) throws IOException {
        TaskRun r = taskRuns.get(taskId);
        if (r == null) {
            // 进程重启后从元数据恢复只读视图;本地档案丢失时从 IginX 行 archiveJson 恢复原路径
            File f = store.testbenchSessionFile(projectId, taskId);
            if (!f.exists()) {
                String archiveJson = null;
                try {
                    archiveJson = testbenchRecordService.queryArchiveJson(projectId, taskId);
                } catch (Exception e) {
                    log.warn("读取IginX试车台任务备份失败: {} / {}", projectId, taskId, e);
                }
                if (archiveJson != null && !archiveJson.trim().isEmpty()) {
                    f.getParentFile().mkdirs();
                    Files.write(f.toPath(), archiveJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    log.info("试车台任务元数据已从IginX备份恢复: {} / {}", projectId, taskId);
                }
            }
            if (f.exists()) {
                Map<String, Object> m = new com.fasterxml.jackson.databind.ObjectMapper().readValue(f, Map.class);
                r = new TaskRun();
                r.projectId = projectId;
                r.taskId = taskId;
                r.kind = String.valueOf(m.getOrDefault("kind", "design_point"));
                r.phase = String.valueOf(m.getOrDefault("phase", "ENDED"));
                r.message = String.valueOf(m.getOrDefault("message", ""));
                r.taskDirectory = String.valueOf(m.getOrDefault("taskDirectory", ""));
                r.adapterDir = new File(store.testbenchWorkDir(projectId, taskId), "adapter").getAbsolutePath();
                r.config = (Map<String, Object>) m.get("config");
            } else {
                throw new IllegalStateException("任务不存在: " + taskId);
            }
        }
        return r;
    }

    private void writeTaskIndex(TaskRun r) {
        Map<String, Object> idx = new LinkedHashMap<>();
        idx.put("taskId", r.taskId);
        idx.put("kind", r.kind);
        idx.put("projectId", r.projectId);
        idx.put("phase", r.phase);
        idx.put("message", r.message);
        idx.put("error", r.error);
        idx.put("createdAt", r.createdAt);
        idx.put("finishedAt", r.finishedAt);
        idx.put("config", r.config);
        idx.put("taskDirectory", r.taskDirectory);
        idx.put("hasExcel", findExcelRecursive(new File(r.taskDirectory == null ? "" : r.taskDirectory)) != null);
        try {
            File metaDir = store.testbenchSessionDir(r.projectId);
            if (!metaDir.exists() && !metaDir.mkdirs()) throw new IOException("无法创建元数据目录");
            // 一次序列化同时用于本地落盘与 IginX 行 archiveJson,保证两处内容完全一致
            String archiveJson = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(idx);
            Files.write(store.testbenchSessionFile(r.projectId, r.taskId).toPath(),
                    archiveJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            // 试车台记录清单(IginX)同步,失败仅告警
            testbenchRecordService.upsertFromIndex(r.projectId, idx, archiveJson);
        } catch (Exception e) {
            log.warn("试车台任务元数据写入失败", e);
            try { testbenchRecordService.upsertFromIndex(r.projectId, idx); } catch (Exception ignore) { }
        }
    }

    /* ================= 适配器 ================= */

    /** dmg_fullmode_task.m:sht_fullmode_session 动作转发(config JSON构造user覆盖)。 */
    private void writeFullmodeAdapter(File ad, File progCopy) throws IOException {
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_fullmode_task(configFile)\n");
        m.append("% F-11 fullmode session adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath(c.programDir, '-begin');\n");
        m.append("rehash;\n");
        m.append("user = struct();\n");
        m.append("if isfield(c, 'cfg') && isstruct(c.cfg)\n");
        m.append("    uf = fieldnames(c.cfg);\n");
        m.append("    for k = 1:numel(uf), user.(uf{k}) = c.cfg.(uf{k}); end\n");
        m.append("end\n");
        m.append("switch lower(c.action)\n");
        m.append("    case 'prepare'\n");
        m.append("        sht_fullmode_session('prepare', user);\n");
        m.append("        r = sht_fullmode_session('begin');\n");
        m.append("    case 'submit'\n");
        m.append("        r = sht_fullmode_session('submit', c.cmd);\n");
        m.append("    case 'advance'\n");
        m.append("        r = sht_fullmode_session('advance', c.cmd.n);\n");
        m.append("    case 'save'\n");
        m.append("        r = sht_fullmode_session('save', c.cmd.folder);\n");
        m.append("    case 'restore'\n");
        m.append("        r = sht_fullmode_session('restore', c.cmd.snapshotFile);\n");
        m.append("    case 'close'\n");
        m.append("        sht_fullmode_session('close'); r = 'ok'; % close has no output\n");
        m.append("    otherwise\n");
        m.append("        r = sht_fullmode_session(lower(c.action));\n");
        m.append("end\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(jsonableFn());
        Files.write(new File(ad, "dmg_fullmode_task.m").toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    /** dmg_designpoint_task.m:sht_design_point_task solve/commit/inspect 转发。 */
    private void writeDesignPointAdapter(File ad, File progCopy) throws IOException {
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_designpoint_task(configFile)\n");
        m.append("% F-09 design point adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath(fullfile(c.programDir, 'design_point_modeling'), '-begin');\n");
        m.append("addpath(c.programDir, '-begin');\n");
        m.append("rehash;\n");
        m.append("switch lower(c.action)\n");
        m.append("    case 'solve'\n");
        m.append("        u = c.cfg;\n");
        // local_prepare asserts the task directory does not exist; program creates it.
        m.append("        u.taskDirectory = fullfile(c.taskDirectory, 'task');\n");
        m.append("        r = sht_design_point_task('solve', u);\n");
        m.append("    case 'commit'\n");
        m.append("        r = sht_design_point_task('commit', fullfile(c.taskDirectory, 'task'));\n");
        m.append("    otherwise\n");
        m.append("        r = sht_design_point_task(lower(c.action), fullfile(c.taskDirectory, 'task'));\n");
        m.append("end\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(jsonableFn());
        Files.write(new File(ad, "dmg_designpoint_task.m").toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    /** dmg_startstop_task.m:prepare→runStage链(独立离线入口同款编排)。 */
    private void writeStartStopAdapter(File ad, File progCopy) throws IOException {
        StringBuilder m = new StringBuilder();
        m.append("function r = dmg_startstop_task(configFile)\n");
        m.append("% F-10 startstop modeling adapter (generated by DataModelGov)\n");
        m.append("% ASCII-only: engine charset is GBK; keep this file free of non-ASCII text.\n");
        m.append("c = jsondecode(fileread(configFile));\n");
        m.append("addpath(fullfile(c.programDir, 'startupstop_modeling'), '-begin');\n");
        m.append("addpath(c.programDir, '-begin');\n");
        m.append("rehash;\n");
        m.append("switch lower(c.action)\n");
        m.append("    case 'run'\n");
        m.append("        u = c.cfg;\n");
        m.append("        u.taskDirectory = fullfile(c.taskDirectory, 'task');\n");
        m.append("        cfg = sht_startstop_modeling_config(u);\n");
        m.append("        task = sht_startstop_modeling_task('prepare', cfg);\n");
        m.append("        stopFlag = fullfile(c.taskDirectory, 'stop_requested');\n");
        m.append("        if ~strcmp(task.status, 'blocked')\n");
        m.append("            for k = 1:numel(cfg.requestedStages)\n");
        m.append("                % cooperative stop: Java writes the flag file between stages\n");
        m.append("                if exist(stopFlag, 'file')\n");
        m.append("                    task.status = 'stopped';\n");
        m.append("                    task.message = 'stop requested; finished stages and artifacts kept';\n");
        m.append("                    break;\n");
        m.append("                end\n");
        m.append("                task = sht_startstop_modeling_task('runstage', task.taskDirectory, cfg.requestedStages{k});\n");
        m.append("                if any(strcmp(task.status, {'paused','failed','blocked'})), break; end\n");
        m.append("            end\n");
        m.append("        end\n");
        m.append("        r = task;\n");
m.append("    case 'savepackage'\n");
        m.append("            r = sht_startstop_modeling_task('savepackage', fullfile(c.taskDirectory, 'task'), c.destination);\n");
        m.append("    otherwise\n");
        m.append("        r = sht_startstop_modeling_task(lower(c.action), fullfile(c.taskDirectory, 'task'));\n");
        m.append("end\n");
        m.append("r = dmg_jsonable(r);\n");
        m.append("payload = jsonencode(r);\n");
        m.append("fid = fopen(c.resultFile, 'w', 'n', 'UTF-8');\n");
        m.append("fwrite(fid, payload, 'char');\n");
        m.append("fclose(fid);\n");
        m.append("r = 'ok';\n");
        m.append("end\n");
        m.append(jsonableFn());
        Files.write(new File(ad, "dmg_startstop_task.m").toPath(), com.tsinghua.matlab.MatlabCharset.bytes(m.toString()));
    }

    private static String jsonableFn() {
        StringBuilder m = new StringBuilder();
        m.append("function s = dmg_jsonable(v)\n");
        m.append("if isa(v,'table')\n");
        m.append("    s = dmg_jsonable(table2struct(v));\n");
        m.append("elseif isstruct(v)\n");
        // 原位遍历(与Tc24Service.matlabJsonableFn同模式):空结构体时numel(s)=0循环自然跳过,
        // 避免取值重建模式下 v.(f{i}) 对空结构体数组展开为零元素逗号列表→零参递归调用报"输入参数的数目不足"
        m.append("    s = v; f = fieldnames(s);\n");
        m.append("    for i = 1:numel(s)\n");
        m.append("        for j = 1:numel(f)\n");
        m.append("            s(i).(f{j}) = dmg_jsonable(s(i).(f{j}));\n");
        m.append("        end\n");
        m.append("    end\n");
        m.append("elseif iscell(v)\n");
        m.append("    for i = 1:numel(v), v{i} = dmg_jsonable(v{i}); end\n");
        m.append("    s = v;\n");
        m.append("else\n");
        m.append("    s = v;\n");
        m.append("end\n");
        m.append("end\n");
        return m.toString();
    }

    /* ================= 程序源与工具 ================= */

    /** m_program_adaptive_tune程序源:项目工作目录优先→target/classes→jar解压兜底。 */
    /** C++ 引擎运行时程序目录(m_program_adaptive_tune):cpp.program-root / matlab.r06.root
     *  配置的程序层优先(共享一份,免逐项目复制),配置缺失时按项目自包含副本兜底(复制+补C_runtime+补丁)。 */
    private File cppProgramSource(String projectId) throws IOException {
        File pd = dmgCppServer != null ? dmgCppServer.programDir("m_program_adaptive_tune") : null;
        if (pd != null && new File(pd, "Start_FullModeSimulation_01.m").isFile()) return pd;
        return ensureProgramSource(projectId);
    }

    /** C++ 引擎 runtime 定位:与 MATLAB resolve_c_root 同源——指向 C_runtime C工程
     *  (三件套 Turboshaft-TS.mdl/Turboshaft-TS-Split.mdl/x64/Release,GTESS 从该目录加载模型/MAP)。
     *  配置层(cpp.program-root/matlab.r06.root)优先;项目自包含副本由 ensureCRuntime 兜底补齐。 */
    private File cppCRuntimeDir(String projectId) throws IOException {
        File configured = dmgCppServer != null ? dmgCppServer.programDir("C_runtime") : null;
        if (hasCProjectFiles(configured)) return configured;

        // 候选程序层：配置交付树 > 项目 workdir/programs > 项目目录/programs > 部署根共享 programs。
        // 旧项目的 programs 目录可能压根不存在，ensureCRuntime 现在会先建目录再从 jar 补齐。
        List<File> roots = new ArrayList<>();
        if (configured != null && configured.getParentFile() != null) roots.add(configured.getParentFile());
        File workRoot = workProgramsDir(projectId).getParentFile();
        if (workRoot != null) roots.add(workRoot);
        try {
            File projectRoot = new File(store.projectDir(projectId), "programs");
            if (!roots.contains(projectRoot)) roots.add(projectRoot);
        } catch (IOException e) {
            log.warn("读取项目目录失败,跳过其 programs 候选: {}", e.getMessage());
        }
        File shared = new File("programs");
        if (!roots.contains(shared)) roots.add(shared);
        File appShared = new File("app/programs");
        if (!roots.contains(appShared)) roots.add(appShared);

        List<String> attempts = new ArrayList<>();
        for (File root : roots) {
            try {
                ensureCRuntime(root);
            } catch (IOException e) {
                attempts.add(root + ": " + e.getMessage());
                continue;
            }
            File cr = new File(root, "C_runtime");
            if (hasCProjectFiles(cr)) return cr;
            File[] subs = root.listFiles(File::isDirectory);
            if (subs != null) {
                for (File d : subs) {
                    if (hasCProjectFiles(d)) return d;
                }
            }
        }
        throw new IOException("未找到C_runtime C工程(需含 Turboshaft-TS.mdl/Turboshaft-TS-Split.mdl/"
                + "x64/Release);请配置 cpp.program-root 指向交付程序层,或在项目程序树下放置C_runtime目录"
                + (attempts.isEmpty() ? "" : ";尝试详情:" + String.join(" | ", attempts)));
    }

    private synchronized File ensureProgramSource(String projectId) throws IOException {
        File user = workProgramsDir(projectId);
        if (new File(user, "Start_FullModeSimulation_01.m").isFile()) {
            ensureCRuntime(user.getParentFile());
            applyProgramPatches(user.getParentFile());
            return user;
        }

        // 配置的磁盘交付树(engine.r06.root)优先于内置资源
        File ext = deliveryProgramsDir();
        File extProg = ext != null ? new File(ext, PROG_SUBDIR) : null;
        if (extProg != null && new File(extProg, "Start_FullModeSimulation_01.m").isFile()) {
            // 优先复制到项目工作目录(项目自包含),失败才回退直接用配置目录运行
            try {
                copyTree(extProg, user);
                ensureCRuntime(user.getParentFile());
                applyProgramPatches(user.getParentFile());
                return user;
            } catch (IOException e) {
                log.warn("试车台程序复制到项目目录失败,改用配置交付树路径运行: {}", e.getMessage());
                ensureCRuntime(ext);
                applyProgramPatches(ext);
                return extProg;
            }
        }

        String base = r06ProgramsBase();
        File c1 = new File("target/classes/" + base + "/" + PROG_SUBDIR);
        File c2 = new File("datamodelgov-server/target/classes/" + base + "/" + PROG_SUBDIR);
        File hit = new File(c1, "Start_FullModeSimulation_01.m").isFile() ? c1
                : (new File(c2, "Start_FullModeSimulation_01.m").isFile() ? c2 : null);
        if (hit != null) {
            // 优先复制到项目工作目录(项目自包含;存量项目首次任务即补齐program/目录),失败才回退classes路径
            try {
                copyTree(hit, user);
                ensureCRuntime(user.getParentFile());
                applyProgramPatches(user.getParentFile());
                return user;
            } catch (IOException e) {
                log.warn("试车台程序复制到项目目录失败,改用classes路径运行: {}", e.getMessage());
                ensureCRuntime(hit.getParentFile());
                applyProgramPatches(hit.getParentFile());
                return hit;
            }
        }

        Path jar = classpathProgramJar();
        if (jar == null) {
            throw new IOException("未找到试车台程序(m_program_adaptive_tune);请在项目工作目录 program/ 下放置程序");
        }
        log.info("从jar解压 m_program_adaptive_tune 到项目工作目录: {} -> {}", jar, user);
        Files.createDirectories(user.toPath());
        String[] prefixes = {
                "BOOT-INF/classes/" + base + "/" + PROG_SUBDIR + "/",
                base + "/" + PROG_SUBDIR + "/"
        };
        int n = 0;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String rel = null;
                for (String prefix : prefixes) {
                    if (e.getName().startsWith(prefix)) { rel = e.getName().substring(prefix.length()); break; }
                }
                if (rel == null || rel.isEmpty()) continue;
                File out = new File(user, rel);
                Files.createDirectories(out.getParentFile().toPath());
                Files.copy(zf.getInputStream(e), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
        }
        if (!new File(user, "Start_FullModeSimulation_01.m").isFile()) {
            throw new IOException("jar 内未找到试车台程序(解压 " + n + " 个文件)");
        }
        ensureCRuntime(user.getParentFile());
        applyProgramPatches(user.getParentFile());
        return user;
    }

    /** C工程运行时三特征(起动停车/全模式 resolve_c_root 按文件特征唯一定位C工程)。 */
    private static boolean hasCProjectFiles(File dir) {
        return dir != null && dir.isDirectory()
                && new File(dir, "Turboshaft-TS.mdl").isFile()
                && new File(dir, "Turboshaft-TS-Split.mdl").isFile()
                // Windows 交付树是 GTESS.dll，麒麟/C++ 引擎侧可能是 GTESS.so，两者都算完整
                && (new File(dir, "x64/Release/GTESS.dll").isFile()
                    || new File(dir, "x64/Release/GTESS.so").isFile());
    }

    /** 确保项目程序树(program/)含C工程(C_runtime):缺失时从交付树classes或jar补齐,否则resolve_c_root报candidate count=0。 */
    private void ensureCRuntime(File programsRoot) throws IOException {
        if (programsRoot == null) return;
        // 旧项目/外部 workdir 可能还没有 programs 目录：必须先建出来，否则下面的 jar 补齐会整体跳过
        if (!programsRoot.isDirectory() && !programsRoot.mkdirs()) {
            throw new IOException("无法创建项目程序树目录: " + programsRoot);
        }
        File[] subs = programsRoot.listFiles(File::isDirectory);
        if (subs != null) {
            for (File d : subs) {
                if (hasCProjectFiles(d)) return; // 项目程序树已有C工程
            }
        }
        File dest = new File(programsRoot, "C_runtime");
        // 配置的磁盘交付树(engine.r06.root)优先于内置资源
        File ext = deliveryProgramsDir();
        if (ext != null) {
            File extC = new File(ext, "C_runtime");
            if (hasCProjectFiles(extC)) {
                copyTree(extC, dest);
                log.info("项目程序树缺C工程,已从配置交付树补齐C_runtime: {} -> {}", extC, dest);
                return;
            }
        }
        String base = r06ProgramsBase();
        File c1 = new File("target/classes/" + base + "/C_runtime");
        File c2 = new File("datamodelgov-server/target/classes/" + base + "/C_runtime");
        File src = hasCProjectFiles(c1) ? c1 : hasCProjectFiles(c2) ? c2 : null;
        if (src != null) {
            copyTree(src, dest);
            log.info("项目程序树缺C工程,已从交付树补齐C_runtime: {} -> {}", src, dest);
            return;
        }
        Path jar = classpathProgramJar();
        if (jar == null) {
            throw new IOException("项目程序树缺C工程(C_runtime)且未找到交付jar;请在项目program/下放置C_runtime目录(含Turboshaft-TS.mdl/Turboshaft-TS-Split.mdl/x64/Release/GTESS.dll)");
        }
        log.info("从jar解压 C_runtime 到项目程序树: {} -> {}", jar, dest);
        Files.createDirectories(dest.toPath());
        String[] prefixes = {
                "BOOT-INF/classes/" + base + "/C_runtime/",
                base + "/C_runtime/"
        };
        int n = 0;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String rel = null;
                for (String prefix : prefixes) {
                    if (e.getName().startsWith(prefix)) { rel = e.getName().substring(prefix.length()); break; }
                }
                if (rel == null || rel.isEmpty()) continue;
                File out = new File(dest, rel);
                Files.createDirectories(out.getParentFile().toPath());
                Files.copy(zf.getInputStream(e), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
        }
        if (!hasCProjectFiles(dest)) {
            throw new IOException("jar 内未找到完整C工程(C_runtime,解压 " + n + " 个文件)");
        }
    }

    /**
     * 交付程序运行期补丁:交付树资源原样不动(约定:不在 src/resources/programs 内修改交付 MATLAB 程序),
     * 已知损坏/兼容问题在项目工作副本(<workdir>/programs/)上由后端修复——MATLAB 执行的正是工作副本。
     * key=programs/ 下相对路径,value=classpath 补丁资源(matlab-patches/)。目标字节与补丁一致则跳过,幂等。
     */
    private static final Map<String, String> PROGRAM_PATCHES = new java.util.LinkedHashMap<>();

    static {
        // 交付树 sht_fullmode_session.m 入库即存在GBK乱码损坏(解析报"字符向量未正常终止/非法使用保留关键字"),
        // 修复版不进交付树,由后端在项目工作副本上覆盖
        PROGRAM_PATCHES.put("m_program_adaptive_tune/sht_fullmode_session.m",
                "matlab-patches/m_program_adaptive_tune/sht_fullmode_session.m");
        // AFO 会话:Simulink 编译缓存(CacheFolder)从"每会话独立 runtime/cache"改为
        // 项目级共享 job/afo/_slCache——桌面客户端同目录反复运行"快"的核心就是这份
        // 缓存复用;模型未变时 Simulink 命中缓存跳过重编译
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_session.m",
                "matlab-patches/AFO_V_2/sht_afo_session.m");
        // AFO prepare:共享 Simulink 编译缓存(_slCache 跨会话)+ 阶段计时(定位准备耗时大头)
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_prepare.m",
                "matlab-patches/AFO_V_2/sht_afo_prepare.m");
        // AFO 初始化:eval 长字符串改脚本文件执行(JIT),修复数学初始化循环逐行解释过慢
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_initialize.m",
                "matlab-patches/AFO_V_2/sht_afo_initialize.m");
        // AFO 结构性手术独立函数(命令替换+记录器+布线+保存,幂等),启动预装配与 prepare 共用
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_surgery.m",
                "matlab-patches/AFO_V_2/sht_afo_surgery.m");
        // AFO 启动预装配:服务启动期在专属引擎里装好改装模型并常驻内存,首场prepare免load免手术
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_presurgery.m",
                "matlab-patches/AFO_V_2/sht_afo_presurgery.m");
        // AFO 显示字典进程级memoize:readtable解析CSV每次1~9s,键=CSV/通道字典mtime+字节数,
        // 文件变化自动失效;引擎复位clear sht_afo_session不影响本函数persistent
        PROGRAM_PATCHES.put("AFO_V_2/sht_afo_catalog.m",
                "matlab-patches/AFO_V_2/sht_afo_catalog.m");
    }

    static void applyProgramPatches(File programsRoot) {
        if (!matlabPatchesNeeded()) return; // cpp 单引擎模式:C++ 不执行 .m,无需补丁与 mtime 刷新
        if (programsRoot == null || !programsRoot.isDirectory()) return;
        java.util.LinkedHashSet<File> changedDirs = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, String> e : PROGRAM_PATCHES.entrySet()) {
            File target = new File(programsRoot, e.getKey());
            byte[] patch = readClasspathResource(e.getValue());
            if (patch == null) {
                log.warn("交付程序补丁资源缺失: {}", e.getValue());
                continue;
            }
            boolean same = false;
            try {
                if (target.isFile() && target.length() == patch.length) {
                    same = java.util.Arrays.equals(patch, Files.readAllBytes(target.toPath()));
                }
            } catch (IOException ignore) {
                // 读失败按不一致处理,走覆盖
            }
            if (same) continue;
            try {
                Files.createDirectories(target.getParentFile().toPath());
                Files.write(target.toPath(), patch);
                changedDirs.add(target.getParentFile());
                log.info("已应用交付程序补丁(交付树不动,后端修复工作副本): {} -> {}", e.getValue(), target);
            } catch (IOException ex) {
                log.warn("交付程序补丁写入失败({}): {}", target, ex.getMessage());
            }
        }
        // 只 touch 补丁实际变化的子树:无条件 touch 会把常驻引擎的全部函数标记过期,
        // 每次 prepare 都触发全量重解析(实测准备耗时 67s→570s);内容未变时引擎缓存保持有效
        for (File dir : changedDirs) {
            if (dir.isDirectory()) touchProgramScripts(dir);
        }
    }

    /**
     * 刷新程序树全部 .m 的修改时间。MATLAB 引擎按文件 mtime 判断是否重读函数:
     * provision 复制保留旧 mtime 时,长命引擎池进程会一直使用启动时解析的旧版函数
     * (实测:磁盘已是新版、新进程调用正常,引擎池却报旧版才有的错误)。touch 后强制重读。
     */
    private static void touchProgramScripts(File programsRoot) {
        try (Stream<Path> walk = Files.walk(programsRoot.toPath())) {
            long now = System.currentTimeMillis();
            int[] n = {0};
            walk.filter(p -> p.toString().endsWith(".m")).forEach(p -> {
                // File.setLastModified 返回 boolean 不抛受检异常;失败(占用/只读)静默跳过,引擎按旧缓存继续
                if (p.toFile().setLastModified(now)) n[0]++;
            });
            if (n[0] > 0) log.info("已刷新{}个MATLAB脚本mtime(强制引擎重读缓存函数): {}", n[0], programsRoot);
        } catch (IOException ex) {
            log.warn("刷新MATLAB脚本mtime失败({}): {}", programsRoot, ex.getMessage());
        }
    }

    private static byte[] readClasspathResource(String path) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) cl = TestbenchService.class.getClassLoader();
        try (java.io.InputStream in = cl.getResourceAsStream(path)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static void copyTree(File src, File dest) throws IOException {
        Files.createDirectories(dest.toPath());
        File[] children = src.listFiles();
        if (children == null) return;
        for (File c : children) {
            File t = new File(dest, c.getName());
            if (c.isDirectory()) copyTree(c, t);
            else Files.copy(c.toPath(), t.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private File workProgramsDir(String projectId) throws IOException {
        try {
            EngineModels.EngineProject proj = store.getProject(projectId);
            if (proj != null && proj.getWorkdir() != null && !proj.getWorkdir().isEmpty()) {
                return new File(new File(proj.getWorkdir()), "programs/m_program_adaptive_tune");
            }
        } catch (IOException e) {
            log.warn("读取项目工作目录失败: {}", projectId);
        }
        return new File(store.projectDir(projectId), "programs/m_program_adaptive_tune");
    }

    /**
     * 创建项目时预置程序源(整树镜像):交付树 programs/ 全部内容复制到 <workdir>/programs/
     * (m_program_adaptive_tune + C_runtime + AFO_V_2,共约34MB;所有项目布局一致,
     * TC24/AFO/试车台/设计点/起动停车入口齐全)。已完整则跳过不覆盖;
     * 旧布局 <workdir>/program 自动改名迁移;缺C_runtime等局部缺失由 ensureCRuntime 兜底;
     * 预置失败由运行时 ensureProgramSource 兜底。
     */
    public void provisionProgramForProject(String projectId) throws IOException {
        File programRoot = workProgramsDir(projectId).getParentFile(); // <workdir>/programs
        // 旧布局迁移:存量项目 program/ → programs/(改名保留数据,同盘原子)
        File workdir = programRoot.getParentFile();
        File legacy = new File(workdir, "program");
        if (legacy.isDirectory() && !programRoot.exists()) {
            try {
                Files.move(legacy.toPath(), programRoot.toPath());
                log.info("项目程序目录已迁移为统一命名: {} -> {}", legacy, programRoot);
            } catch (IOException e) {
                log.warn("程序目录改名迁移失败(按新布局重新预置): {} -> {}: {}", legacy, programRoot, e.getMessage());
            }
        }
        boolean complete = new File(programRoot, "m_program_adaptive_tune/Start_FullModeSimulation_01.m").isFile();
        if (complete) {
            ensureCRuntime(programRoot); // 程序在但C工程可能缺(旧项目),补齐后即完整
            applyProgramPatches(programRoot); // 已知交付程序损坏在副本上修复(交付树不动)
            return;
        }
        // 来源顺序:配置磁盘交付树 → 工作区resources整树 → target/classes整树 → jar前缀解压(均为R06 programs层)
        String base = r06ProgramsBase();
        File src = deliveryProgramsDir();
        if (src == null || !src.isDirectory()) src = new File("datamodelgov-server/src/main/resources/" + base);
        if (!src.isDirectory()) src = new File("src/main/resources/" + base);
        if (!src.isDirectory()) src = new File("target/classes/" + base);
        if (!src.isDirectory()) src = new File("datamodelgov-server/target/classes/" + base);
        if (src.isDirectory()) {
            log.info("预置程序树(整树镜像)到项目工作目录: {} -> {}", src, programRoot);
            copyTree(src, programRoot);
        } else {
            Path jar = classpathProgramJar();
            if (jar == null) throw new IOException("未找到交付程序树(resources/classpath/jar均无)");
            log.info("从jar解压预置程序树(整树): {} -> {}", jar, programRoot);
            Files.createDirectories(programRoot.toPath());
            String[] prefixes = {
                    "BOOT-INF/classes/" + base + "/",
                    base + "/"
            };
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    java.util.zip.ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    String rel = null;
                    for (String prefix : prefixes) {
                        if (e.getName().startsWith(prefix)) { rel = e.getName().substring(prefix.length()); break; }
                    }
                    if (rel == null || rel.isEmpty()) continue;
                    File out = new File(programRoot, rel);
                    Files.createDirectories(out.getParentFile().toPath());
                    Files.copy(zf.getInputStream(e), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        // 兜底校验:C_runtime 缺失(如旧版jar)时按三特征补齐
        ensureCRuntime(programRoot);
        applyProgramPatches(programRoot);
    }

    private Path classpathProgramJar() {
        try (Stream<Path> roots = Files.walk(Paths.get("").toAbsolutePath(), 3)) {
            return roots.filter(pp -> pp.getFileName() != null
                            && pp.getFileName().toString().endsWith(".jar")
                            && pp.getFileName().toString().startsWith("datamodelgov-server"))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 元数据目录扫描(kind过滤:fullmode会话带kind=fullmode;任务列表排除fullmode)。 */
    private List<Map<String, Object>> listMeta(File dir, String kindFilter) {
        List<Map<String, Object>> list = new ArrayList<>();
        File[] files = dir.listFiles((d, n) -> n.toLowerCase().endsWith(".json"));
        if (files == null) return list;
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (File f : files) {
            try {
                Map<String, Object> m = om.readValue(f, Map.class);
                String kind = String.valueOf(m.getOrDefault("kind", "design_point"));
                if ("fm-".equals(kindFilter) && !"fullmode".equals(kind)) continue;
                if (!"fm-".equals(kindFilter) && "fullmode".equals(kind)) continue;
                File od = new File(String.valueOf(m.getOrDefault("outputDir", m.getOrDefault("taskDirectory", ""))));
                m.put("hasExcel", findExcelRecursive(od) != null);
                if ("fullmode".equals(kind)) {
                    m.put("hasSnapshot", findFileRecursive(od, "snapshot.mat") != null);
                    m.put("hasResult", new File(od, "adapter/fm-result-result.json").isFile()
                            || new File(od, "result.json").isFile());
                }
                list.add(m);
            } catch (Exception e) {
                log.warn("试车台元数据读取失败: {}", f);
            }
        }
        list.sort((a, b) -> Long.compare(
                b.get("createdAt") instanceof Number ? ((Number) b.get("createdAt")).longValue() : 0,
                a.get("createdAt") instanceof Number ? ((Number) a.get("createdAt")).longValue() : 0));
        return list;
    }

    private File findExcelRecursive(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        try (Stream<Path> walk = Files.walk(dir.toPath(), 4)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .max(Comparator.comparingLong(File::lastModified))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private void logLine(FullmodeSession s, String line) {
        MatlabLogRing.append("[FM " + s.runId + "] " + line);
    }

    private void closeEngine(MatlabEngine eng) {
        if (eng != null) {
            try {
                eng.close();
            } catch (Exception e) {
                log.warn("引擎关闭失败", e);
            }
        }
    }

    private boolean isTerminal(String phase) {
        return "ENDED".equals(phase) || "FAILED".equals(phase) || "CLOSED".equals(phase) || "COMMITTED".equals(phase);
    }

    /**
     * 释放项目占用的MATLAB引擎(删除项目前调用):关闭该项目全模式会话引擎与一次性任务引擎,
     * 避免引擎进程工作目录锁住项目目录导致删除失败(Windows下进程占用无法删目录)。
     */
    public void releaseProjectEngines(String projectId) {
        FullmodeSession s = fmSession;
        if (s != null && projectId != null && projectId.equals(s.projectId)) {
            closeEngine(s.engine);
            s.engine = null;
            s.phase = "CLOSED";
            s.message = "项目已删除,会话关闭";
            log.info("删除项目前释放全模式会话引擎: runId={}", s.runId);
        }
        for (TaskRun r : taskRuns.values()) {
            if (projectId != null && projectId.equals(r.projectId) && r.engine != null) {
                closeEngine(r.engine);
                r.engine = null;
                if (!isTerminal(r.phase)) {
                    r.phase = "FAILED";
                    r.error = "项目已删除,任务终止";
                }
                log.info("删除项目前释放任务引擎: task={}", r.taskId);
            }
        }
    }
}
