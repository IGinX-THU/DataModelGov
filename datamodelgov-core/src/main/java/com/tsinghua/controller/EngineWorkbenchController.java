package com.tsinghua.controller;

import com.tsinghua.auth.annotation.RequirePermission;
import com.tsinghua.auth.enums.Permission;
import com.tsinghua.engine.EngineModels;
import com.tsinghua.engine.EngineProjectStore;
import com.tsinghua.engine.Tc24Service;
import com.tsinghua.model.Result;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import com.tsinghua.entity.FileLibraryEntity;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作台域模型 API(首链:稳态试车建模)。
 * 项目/任务/模型成果的文件存储与 TC24 任务执行。
 */
@Api(tags = "工作台-发动机项目")
@Slf4j
@RestController
@RequestMapping("/api/engine")
@CrossOrigin
public class EngineWorkbenchController {

    @Autowired
    private EngineProjectStore store;

    @Autowired
    private com.tsinghua.engine.EngineTaskRecordService taskRecordService;

    @Autowired
    private com.tsinghua.engine.EngineModelRecordService modelRecordService;

    @Autowired
    private com.tsinghua.engine.EngineUqRecordService uqRecordService;

    @Autowired
    private com.tsinghua.engine.EnginePredictionRecordService predictionRecordService;

    @Autowired
    private com.tsinghua.engine.EngineAfoSessionService afoSessionService;

    @Autowired
    private com.tsinghua.engine.EngineTestbenchRecordService testbenchRecordService;

    @Autowired
    private Tc24Service tc24Service;

    @Autowired
    private com.tsinghua.engine.AfoService afoService;

    @Autowired
    private com.tsinghua.engine.TestbenchService testbenchService;

    @Autowired
    private com.tsinghua.engine.F3FlightService f3FlightService;

    @Autowired
    private com.tsinghua.engine.EngineProjectMetaService metaService;

    @Autowired
    private com.tsinghua.service.ProgramService programService;

    @Autowired(required = false)
    private com.tsinghua.dmgcpp.DmgCppServerManager dmgCppServer;

    @Autowired(required = false)
    private com.tsinghua.dmgcpp.DmgCppProperties dmgCppProperties;

    @Autowired
    private cn.edu.tsinghua.iginx.session_v2.IginXClient iginxClient;

    /* ---------- 项目 ---------- */

    /** 项目归属校验:owner 为空视为历史遗留数据,仅管理员可见;非创建人一律拒绝。 */
    private String accessDenied(EngineModels.EngineProject p) {
        if (p == null) return "项目不存在";
        String user = com.tsinghua.auth.util.AuthUtil.getCurrentUsername();
        if (com.tsinghua.auth.util.AuthUtil.isAdmin()) return null;
        if (p.getOwner() != null && !p.getOwner().isEmpty() && !p.getOwner().equals(user)) {
            return "无权访问该项目(创建人:" + p.getOwner() + ")";
        }
        if (p.getOwner() == null || p.getOwner().isEmpty()) {
            return "无权访问该项目(历史项目仅管理员可见)";
        }
        return null;
    }

    /** 清单清理辅助:失败记录名称,不中断其余清单清理。 */
    private void tryDel(List<String> fails, String label, java.util.concurrent.Callable<Integer> action) {
        try {
            action.call();
        } catch (Exception e) {
            fails.add(label + "(" + e.getMessage() + ")");
        }
    }

    /**
     * 新建试车更新任务的数据预填(图01-17:同一稳态任务的TC27数据使用方式):
     * 原训练均值/原测试集取上游父模型的溯源数据(缺溯源时回退来源任务);
     * 新增历程继承同父最近一次更新任务已上传文件。均复制进本任务input目录,不跨任务引用。
     */
    private void prefillUpdateFiles(String pid, EngineModels.ModelingTask t, EngineModels.ModelAsset parent) {
        try {
            File dir = new File(store.taskWorkDir(pid, t.getId()), "input");
            if (!dir.exists() && !dir.mkdirs()) return;
            // 1) 原均值/原测试:父模型溯源数据 → 回退来源任务
            String baseTraining = parent.getTrainingFile();
            String baseTest = parent.getTestFile();
            EngineModels.ModelingTask baseTask = parent.getTaskId() == null ? null : store.getTask(pid, parent.getTaskId());
            if (baseTraining == null && baseTask != null) baseTraining = baseTask.getTrainingFile();
            if (baseTest == null && baseTask != null) baseTest = baseTask.getTestFile();
            if (baseTraining != null) t.setTrainingFile(copyIntoInput(dir, baseTraining));
            if (baseTest != null) t.setTestFile(copyIntoInput(dir, baseTest));
            // 2) 新增历程:同父最近一次更新任务已上传的历程(含其原测试覆写)
            for (EngineModels.ModelingTask x : store.listTasks(pid)) {
                if (x.getId().equals(t.getId())) continue;
                if (!"steady_update".equals(x.getKind()) || !parent.getId().equals(x.getUpstreamModelId())) continue;
                if (t.getHistoryFile() == null && x.getHistoryFile() != null) {
                    t.setHistoryFile(copyIntoInput(dir, x.getHistoryFile()));
                }
                if (x.getHistoryTestFile() != null) {
                    t.setHistoryTestFile(copyIntoInput(dir, x.getHistoryTestFile()));
                }
                break; // listTasks按创建时间倒序,首个同父任务即最近一次
            }
            if (t.getTrainingFile() != null || t.getHistoryFile() != null) {
                t.setMessage("已预填历史数据(原均值" + (t.getTrainingFile() != null ? "已带入" : "缺失")
                        + ";新增历程" + (t.getHistoryFile() != null ? "已带入" : "待上传")
                        + ");可替换后重新准备数据");
            }
        } catch (Exception e) {
            log.warn("更新任务数据预填失败: {}", t.getId(), e);
        }
    }

    /** 把历史数据文件复制进本任务input目录(复制而非引用,避免源任务删除后断链);失败返回null不阻断创建。 */
    private String copyIntoInput(File dir, String srcPath) {
        try {
            File s = new File(srcPath);
            if (!s.isFile()) return null;
            File d = new File(dir, s.getName());
            java.nio.file.Files.copy(s.toPath(), d.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return d.getAbsolutePath();
        } catch (Exception e) {
            log.warn("预填文件复制失败: {}", srcPath, e);
            return null;
        }
    }

    @ApiOperation("创建项目(类型/发动机/保存位置;元数据入IginX,owner=当前用户)")
    @PostMapping("/projects")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.EngineProject> createProject(@RequestBody Map<String, Object> body) {
        EngineModels.EngineProject p = new EngineModels.EngineProject();
        p.setName((String) body.getOrDefault("name", "未命名项目"));
        p.setType((String) body.getOrDefault("type", "个性化自适应建模"));
        p.setEngineId((String) body.getOrDefault("engineId", "E-001"));
        p.setLocation((String) body.get("location"));
        p.setDesc((String) body.get("desc"));
        p.setOwner(com.tsinghua.auth.util.AuthUtil.getCurrentUsername());
        try {
            // 同名校验:项目名唯一,避免同名目录互相覆盖(workdir按项目名生成)
            for (com.tsinghua.entity.EngineProjectEntity e : metaService.queryList(null, 1, 500)) {
                if (p.getName() != null && p.getName().equals(e.getName())) {
                    return Result.error("项目名称已存在: " + p.getName() + ",请更换名称");
                }
            }
            p = store.saveProject(p);
            // 统一预置(整树镜像,所有项目目录结构一致):交付树 programs/ 全部内容
            // (m_program_adaptive_tune + C_runtime + AFO_V_2)复制到 <workdir>/program/,
            // TC24/AFO/试车台/设计点/起动停车入口齐全;失败仅告警由运行时ensure兜底
            try {
                testbenchService.provisionProgramForProject(p.getId());
            } catch (Exception pe) {
                log.warn("项目程序源预置失败(运行时将兜底): {} -> {}", p.getName(), pe.getMessage());
            }
            // 交付examples示例文件按建模任务类型初始化到项目文件库(带"示例·"kind标签,前端可按类型筛选带入)
            try {
                provisionExampleLibrary(p.getId());
            } catch (Exception pe) {
                log.warn("示例文件库初始化失败(不影响建项): {} -> {}", p.getName(), pe.getMessage());
            }
            return Result.success(p);
        } catch (Exception e) {
            log.error("创建项目失败", e);
            return Result.error("创建项目失败: " + e.getMessage());
        }
    }

    @ApiOperation("删除项目(元数据+任务/模型/评估/预测/会话记录;工作目录仅清本系统写入部分)")
    @DeleteMapping("/projects/{pid}")
    @RequirePermission(Permission.CREATE)
    public Result<Boolean> deleteProject(@PathVariable("pid") String pid,
                                         @RequestParam(value = "name", required = false) String name) {
        try {
            EngineModels.EngineProject p = store.getProject(pid, name);
            if (p == null) return Result.error("项目不存在");
            String denied = accessDenied(p);
            if (denied != null) return Result.error(denied);
            // 先释放该项目占用的MATLAB引擎(引擎进程工作目录锁住项目目录会导致删除失败)
            try {
                testbenchService.releaseProjectEngines(pid);
            } catch (Exception re) {
                log.warn("释放项目MATLAB引擎失败(继续尝试删除): {}", pid, re);
            }
            store.deleteProject(pid);
            boolean metaDeleted = metaService.delete(Long.parseLong(pid));
            if (!metaDeleted) {
                return Result.error("项目记录删除未生效(IginX),请稍后重试或联系管理员");
            }
            // 清单类 IginX 记录一并清理(运行记录/模型成果/UQ/预测/AFO会话/试车台记录)
            List<String> delFail = new ArrayList<>();
            tryDel(delFail, "运行记录", () -> taskRecordService.deleteByProject(pid));
            tryDel(delFail, "模型成果", () -> modelRecordService.deleteByProject(pid));
            tryDel(delFail, "UQ记录", () -> uqRecordService.deleteByProject(pid));
            tryDel(delFail, "预测记录", () -> predictionRecordService.deleteByProject(pid));
            tryDel(delFail, "仿真记录", () -> afoSessionService.deleteByProject(pid));
            tryDel(delFail, "试车台记录", () -> testbenchRecordService.deleteByProject(pid));
            tryDel(delFail, "文件库索引", () -> fileLibraryMetaService.deleteByProject(pid));
            if (!delFail.isEmpty()) {
                log.warn("项目清单记录清理失败: {} -> {}", pid, delFail);
                return Result.error("项目已删除,但部分清单记录清理失败: " + String.join("、", delFail));
            }
            log.info("项目已删除: {} ({})", p.getName(), pid);
            return Result.success(true);
        } catch (Exception e) {
            log.error("删除项目失败", e);
            return Result.error("删除项目失败: " + e.getMessage());
        }
    }

    @ApiOperation("项目列表(旧口径:不分页,仅兼容展示;建议用 /projects/list+count)")
    @GetMapping("/projects")
    @RequirePermission(Permission.READ)
    public Result<List<EngineModels.EngineProject>> listProjects() {
        try {
            List<EngineModels.EngineProject> out = new ArrayList<>();
            for (com.tsinghua.entity.EngineProjectEntity e : metaService.queryList(null, 1, 500)) {
                out.add(metaToProject(e));
            }
            return Result.success(out);
        } catch (Exception e) {
            return Result.error("读取项目失败: " + e.getMessage());
        }
    }

    @ApiOperation("项目分页列表(owner SQL条件隔离,管理员可见全部)")
    @GetMapping("/projects/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EngineProjectEntity>> listProjectsPage(
            @RequestParam(value = "name", required = false) String name,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        return Result.success(metaService.queryList(name, pageNum, pageSize));
    }

    @ApiOperation("项目总数(与分页列表同过滤口径)")
    @GetMapping("/projects/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countProjects(@RequestParam(value = "name", required = false) String name) {
        return Result.success(metaService.countList(name));
    }

    private EngineModels.EngineProject metaToProject(com.tsinghua.entity.EngineProjectEntity e) {
        EngineModels.EngineProject p = new EngineModels.EngineProject();
        p.setId(e.getId() == null ? null : String.valueOf(e.getId()));
        p.setName(e.getName());
        p.setType(e.getType());
        p.setEngineId(e.getEngineId());
        p.setLocation(e.getLocation());
        p.setWorkdir(e.getWorkdir());
        p.setDesc(e.getDesc());
        p.setOwner(e.getOwner());
        p.setCreatedAt(e.getCreateTime());
        return p;
    }

    @ApiOperation("项目详情(含任务与模型;latestPerKind=true时任务表按类型去重只留最新一条,供项目概览)")
    @GetMapping("/projects/detail")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> projectDetail(@RequestParam("projectId") String pid,
            @RequestParam(value = "latestPerKind", required = false, defaultValue = "false") boolean latestPerKind) {
        try {
            EngineModels.EngineProject p = store.getProject(pid);
            String denied = accessDenied(p);
            if (denied != null) return Result.error(denied);
            List<EngineModels.ModelingTask> tasks = store.listTasks(pid);
            if (latestPerKind) {
                // listTasks已按创建时间倒序,每个kind取首次出现的即最新一条(项目概览口径)
                Map<String, EngineModels.ModelingTask> firstByKind = new LinkedHashMap<>();
                for (EngineModels.ModelingTask t : tasks) firstByKind.putIfAbsent(t.getKind(), t);
                tasks = new ArrayList<>(firstByKind.values());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("project", p.toMap());
            out.put("tasks", tasks);
            out.put("models", store.listModels(pid));
            return Result.success(out);
        } catch (IOException e) {
            return Result.error("读取项目失败: " + e.getMessage());
        }
    }

    @ApiOperation("下载项目(打包工作目录为ZIP;备份副本每次覆盖 program/backup/<pid>/*.zip,备份记录按项目ID覆盖入 IGinX)")
    @GetMapping("/projects/{pid}/download")
    @RequirePermission(Permission.READ)
    public org.springframework.http.ResponseEntity<?> downloadProject(@PathVariable("pid") String pid) {
        EngineModels.EngineProject p;
        try {
            p = store.getProject(pid);
        } catch (IOException e) {
            return org.springframework.http.ResponseEntity.status(500)
                    .body(Result.error("读取项目失败: " + e.getMessage()));
        }
        String denied = accessDenied(p);
        if (denied != null) {
            return org.springframework.http.ResponseEntity.status(403).body(Result.error(denied));
        }
        File root = new File(p.getWorkdir());
        if (!root.isDirectory()) {
            return org.springframework.http.ResponseEntity.status(404)
                    .body(Result.error("项目工作目录不存在: " + root.getAbsolutePath()));
        }
        try {
            // 1) 打包:固定文件名(不带时间戳),每次下载覆盖上一份备份,不累积冗余文件;
            //    先写 .part 临时文件再 REPLACE_EXISTING 原子覆盖,避免下载到半截包
            File backups = new File(new File("program", "backup"), pid);
            if (!backups.isDirectory() && !backups.mkdirs()) {
                throw new IOException("备份目录创建失败: " + backups.getAbsolutePath());
            }
            File zip = new File(backups, safeZipName(p.getName()) + ".zip");
            File tmp = new File(backups, zip.getName() + ".part");
            long[] stat = zipDir(root, tmp);
            java.nio.file.Files.move(tmp.toPath(), zip.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            // 2) 备份记录入 IGinX(best-effort:IGinX 不可用不阻断下载);
            //    id 固定为项目ID → 同一项目每次覆盖同一条记录,不产生历史冗余行
            try {
                long ts = System.currentTimeMillis();
                long bkId;
                try {
                    bkId = Long.parseLong(pid);
                } catch (NumberFormatException ex) {
                    bkId = Math.abs(pid.hashCode());
                }
                com.tsinghua.entity.ProjectBackupEntity rec = com.tsinghua.entity.ProjectBackupEntity.builder()
                        .id(bkId).projectId(p.getId()).projectName(p.getName())
                        .owner(com.tsinghua.auth.util.AuthUtil.getCurrentUsername())
                        .zipName(zip.getName()).zipPath(zip.getAbsolutePath())
                        .sizeBytes(stat[0]).fileCount(stat[1]).dirCount(stat[2])
                        .backupTime(ts).build();
                iginxClient.getWriteClient().writeMeasurement(rec);
            } catch (Exception e) {
                log.warn("项目备份记录写入 IGinX 失败(不影响下载): {}", pid, e);
            }

            // 3) 流式返回 ZIP(文件名 UTF-8 编码,兼容中文项目名)
            String fname = java.net.URLEncoder.encode(zip.getName(), "UTF-8").replace("+", "%20");
            return org.springframework.http.ResponseEntity.ok()
                    .header("Content-Disposition", "attachment; filename*=UTF-8''" + fname)
                    .header("Content-Type", "application/zip")
                    .contentLength(zip.length())
                    .body(new org.springframework.core.io.FileSystemResource(zip));
        } catch (IOException e) {
            return org.springframework.http.ResponseEntity.status(500)
                    .body(Result.error("打包失败: " + e.getMessage()));
        }
    }

    /** ZIP 文件名安全化:去路径分隔与非法字符,空则回退项目ID。 */
    private static String safeZipName(String name) {
        String s = name == null ? "" : name.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        return s.isEmpty() ? "project" : s;
    }

    /**
     * 递归打包目录为 ZIP(UTF-8 文件名,支持中文)。
     * 返回 {ZIP字节数, 文件数, 目录数};跳过无法读取的文件,不中断打包。
     */
    private static long[] zipDir(File root, File out) throws IOException {
        java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(out.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        long[] stat = new long[3];
        try {
            zipInto(zos, root, "", stat);
        } finally {
            zos.close();
        }
        stat[0] = out.length();
        return stat;
    }

    /** zipDir 递归辅助:relPrefix 为空表示根;目录条目以 '/' 结尾保持压缩包内目录结构。 */
    private static void zipInto(java.util.zip.ZipOutputStream zos, File dir, String relPrefix, long[] stat) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String rel = relPrefix + f.getName();
            if (f.isDirectory()) {
                stat[2]++;
                zos.putNextEntry(new java.util.zip.ZipEntry(rel + "/"));
                zos.closeEntry();
                zipInto(zos, f, rel + "/", stat);
            } else if (f.isFile()) {
                try (InputStream in = Files.newInputStream(f.toPath())) {
                    zos.putNextEntry(new java.util.zip.ZipEntry(rel));
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) zos.write(buf, 0, n);
                    zos.closeEntry();
                    stat[1]++;
                } catch (IOException e) {
                    log.warn("打包跳过不可读文件: {}", f.getAbsolutePath(), e);
                }
            }
        }
    }

    @ApiOperation("建模任务运行记录分页列表(SQL分页,与/projects/list同模式)")
    @GetMapping("/projects/{pid}/records/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EngineTaskRecordEntity>> pageRecords(
            @PathVariable("pid") String pid,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillTaskRecords(pid);
        // 只展示仍能打开的记录:task.json 档案随重新部署/工作目录变更丢失时,
        // IginX 记录行虽在但点开必报"任务不存在",直接从列表剔除(与 count 同口径)。
        List<com.tsinghua.entity.EngineTaskRecordEntity> all = taskRecordService.queryList(pid, null, null);
        List<com.tsinghua.entity.EngineTaskRecordEntity> live = new ArrayList<>();
        for (com.tsinghua.entity.EngineTaskRecordEntity row : all) {
            if (row.getTaskId() == null) continue;
            try {
                if (store.getTask(pid, row.getTaskId()) != null) live.add(row);
            } catch (Exception e) {
                log.debug("运行记录档案缺失,跳过: {} / {}", pid, row.getTaskId());
            }
        }
        int from = (Math.max(1, pageNum) - 1) * Math.max(1, pageSize);
        if (from >= live.size()) return Result.success(new ArrayList<>());
        return Result.success(new ArrayList<>(live.subList(from, Math.min(from + Math.max(1, pageSize), live.size()))));
    }

    @ApiOperation("建模任务运行记录总数(SQL,与列表同过滤口径)")
    @GetMapping("/projects/{pid}/records/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countRecords(@PathVariable("pid") String pid) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillTaskRecords(pid);
        // 与 pageRecords 同源:只计档案仍在的记录,避免"列表有行、点开不存在"。
        long live = 0;
        for (com.tsinghua.entity.EngineTaskRecordEntity row : taskRecordService.queryList(pid, null, null)) {
            if (row.getTaskId() == null) continue;
            try {
                if (store.getTask(pid, row.getTaskId()) != null) live++;
            } catch (Exception ignored) { }
        }
        return Result.success(live);
    }

    /** 存量任务回填:记录表为空而文件任务存在时(如升级部署后首次访问),把文件任务档案同步进记录表;
     *  之后由 EngineProjectStore.saveTask 挂钩保持增量同步。 */
    private void backfillTaskRecords(String pid) {
        try {
            if (taskRecordService.countList(pid) > 0) return;
            List<EngineModels.ModelingTask> tasks = store.listTasks(pid);
            for (EngineModels.ModelingTask t : tasks) {
                try {
                    taskRecordService.upsertFromTask(t);
                } catch (Exception e) {
                    log.warn("运行记录回填失败: task={}", t.getId(), e);
                }
            }
        } catch (Exception e) {
            log.warn("运行记录回填检查失败: projectId={}", pid, e);
        }
        reconcileTransientMode(pid);
    }

    /** 过渡态标记对齐:旧版前端建档的过渡态任务档案无transientMode标记,运行记录类型
     *  误显示为「基础稳态点建模」。以任务档案为准重写steady行;档案缺标记但计算路径为
     *  transient_instant(过渡态入口创建时必选)的,补写档案标记并落盘(saveTask挂钩同步记录行)。 */
    private void reconcileTransientMode(String pid) {
        try {
            List<com.tsinghua.entity.EngineTaskRecordEntity> rows = taskRecordService.queryList(pid, 1, 500);
            boolean need = rows.stream().anyMatch(r -> "steady".equals(r.getKind())
                    && (r.getTransientMode() == null || r.getTransientMode().trim().isEmpty()));
            if (!need) return;
            for (EngineModels.ModelingTask t : store.listTasks(pid)) {
                boolean tr = Boolean.TRUE.equals(t.getTransientMode())
                        || "transient_instant".equalsIgnoreCase(t.getRoute());
                if (!tr) continue;
                try {
                    if (!Boolean.TRUE.equals(t.getTransientMode())) {
                        t.setTransientMode(true);
                        store.saveTask(t); // 档案补标记,挂钩同步记录行
                    } else {
                        taskRecordService.upsertFromTask(t);
                    }
                } catch (Exception e) {
                    log.warn("过渡态标记对齐失败: task={}", t.getId(), e);
                }
            }
        } catch (Exception e) {
            log.warn("过渡态标记对齐检查失败: projectId={}", pid, e);
        }
    }

    /** 项目读取校验(读取项目失败/无权访问返回错误文案,通过返回null)。 */
    private String projectReadDenied(String pid) {
        try {
            return accessDenied(store.getProject(pid));
        } catch (IOException e) {
            return "读取项目失败: " + e.getMessage();
        }
    }

    /* ---------- 清单分页(模型成果/UQ记录/预测记录;IginX SQL,文件为事实源) ---------- */

    @ApiOperation("模型成果清单分页(SQL;原 /models 全量接口保留供选择器/详情使用)")
    @GetMapping("/projects/{pid}/models/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EngineModelAssetEntity>> pageModels(
            @PathVariable("pid") String pid,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillModels(pid);
        List<com.tsinghua.entity.EngineModelAssetEntity> rows = modelRecordService.queryList(pid, pageNum, pageSize);
        // IginX 清单查询失败/为空时以本地 models/*.json 兜底(文件为事实源),避免"已保存却看不到"
        if (rows.isEmpty()) rows = localModelRows(pid, pageNum, pageSize);
        return Result.success(rows);
    }

    @ApiOperation("模型成果总数(SQL)")
    @GetMapping("/projects/{pid}/models/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countModels(@PathVariable("pid") String pid) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillModels(pid);
        long n = modelRecordService.countList(pid);
        if (n == 0) {
            try { n = store.listModels(pid).size(); }
            catch (Exception e) { log.warn("模型成果文件计数兜底失败: projectId={}", pid, e); }
        }
        return Result.success(n);
    }

    /** 模型成果清单回填:按自然键补齐"本地已有、IginX 缺行"的成果。
     *  原实现只在 count==0 时整体回填;一旦清单里已有任意一行(例如导入过一份模型),
     *  新登记成果若 IginX 同步失败就永远不被补齐,页面显示"暂无模型成果"。
     *  文件 models/*.json 为事实源,每次清单查询做一次差集补齐,幂等且只补缺行。 */
    private void backfillModels(String pid) {
        try {
            java.util.Set<String> known = new java.util.HashSet<>();
            for (com.tsinghua.entity.EngineModelAssetEntity row : modelRecordService.queryAll(pid)) {
                if (row.getModelId() != null) known.add(row.getModelId());
            }
            for (EngineModels.ModelAsset m : store.listModels(pid)) {
                if (m.getId() != null && !known.contains(m.getId())) {
                    // 回填也把 models/*.json 全文写进 archiveJson,后续查询直接读关系表字段
                    modelRecordService.upsertFromModel(m, store.modelArchiveJson(pid, m.getId()));
                }
            }
        } catch (Exception e) {
            log.warn("模型成果清单回填失败: projectId={}", pid, e);
        }
    }

    /** IginX 清单不可用/为空时的文件兜底:models/*.json 按登记时间倒序分页,字段与清单实体同形。 */
    private List<com.tsinghua.entity.EngineModelAssetEntity> localModelRows(String pid, Integer pageNum, Integer pageSize) {
        List<com.tsinghua.entity.EngineModelAssetEntity> out = new ArrayList<>();
        try {
            for (EngineModels.ModelAsset m : store.listModels(pid)) {
                Long ts = m.getCreatedAt() == null ? 0L : m.getCreatedAt();
                out.add(new com.tsinghua.entity.EngineModelAssetEntity()
                        .setId(ts).setCreateTime(ts)
                        .setProjectId(m.getProjectId()).setModelId(m.getId()).setTaskId(m.getTaskId())
                        .setName(m.getName()).setSourceBusiness(m.getSourceBusiness()).setStage(m.getStage())
                        .setRoute(m.getRoute()).setResultStatus(m.getResultStatus()).setEngineId(m.getEngineId())
                        .setParentModelId(m.getParentModelId())
                        .setUqCount(m.getUqRecordIds() == null ? 0 : m.getUqRecordIds().size())
                        .setDeliveryFile(m.getDeliveryWorkbookFile()));
            }
            out.sort(Comparator.comparing(com.tsinghua.entity.EngineModelAssetEntity::getCreateTime,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            int pn = Math.max(1, pageNum == null ? 1 : pageNum);
            int ps = Math.max(1, pageSize == null ? 10 : pageSize);
            int from = Math.min(out.size(), (pn - 1) * ps);
            int to = Math.min(out.size(), from + ps);
            return from < to ? new ArrayList<>(out.subList(from, to)) : new ArrayList<>();
        } catch (Exception e) {
            log.warn("模型成果文件兜底失败: projectId={}", pid, e);
            return out;
        }
    }

    @ApiOperation("UQ评估记录清单分页(SQL)")
    @GetMapping("/projects/{pid}/uq-records/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EngineUqRecordEntity>> pageUqRecords(
            @PathVariable("pid") String pid,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillUqRecords(pid);
        return Result.success(uqRecordService.queryList(pid, pageNum, pageSize));
    }

    @ApiOperation("UQ评估记录总数(SQL)")
    @GetMapping("/projects/{pid}/uq-records/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countUqRecords(@PathVariable("pid") String pid) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillUqRecords(pid);
        return Result.success(uqRecordService.countList(pid));
    }

    private void backfillUqRecords(String pid) {
        try {
            // 差集补齐(不只 count==0 时全量):凡本地 uq/*.json 有而清单缺行的一律补,
            // 且补行必须带 uq/*.json 全文到 archiveJson,查询/恢复直接读字段不回读文件
            java.util.Set<String> known = new java.util.HashSet<>();
            for (com.tsinghua.entity.EngineUqRecordEntity row : uqRecordService.queryAll(pid)) {
                if (row.getUqId() != null) known.add(row.getUqId());
            }
            for (EngineModels.UqRecord r : store.listUqRecords(pid)) {
                if (r.getId() != null && !known.contains(r.getId())) {
                    uqRecordService.upsertFromUq(r, store.uqArchiveJson(pid, r.getId()));
                }
            }
        } catch (Exception e) {
            log.warn("UQ记录清单回填失败: projectId={}", pid, e);
        }
    }

    @ApiOperation("输出预测记录清单分页(SQL)")
    @GetMapping("/projects/{pid}/predictions/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EnginePredictionEntity>> pagePredictions(
            @PathVariable("pid") String pid,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillPredictions(pid);
        return Result.success(predictionRecordService.queryList(pid, pageNum, pageSize));
    }

    @ApiOperation("输出预测记录总数(SQL)")
    @GetMapping("/projects/{pid}/predictions/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countPredictions(@PathVariable("pid") String pid) {
        String denied = projectReadDenied(pid);
        if (denied != null) return Result.error(denied);
        backfillPredictions(pid);
        return Result.success(predictionRecordService.countList(pid));
    }

    private void backfillPredictions(String pid) {
        try {
            // 差集补齐 + 回填带 predictions/*.json 全文(与 backfillModels/backfillUqRecords 同口径)
            java.util.Set<String> known = new java.util.HashSet<>();
            for (com.tsinghua.entity.EnginePredictionEntity row : predictionRecordService.queryAll(pid)) {
                if (row.getRecId() != null) known.add(row.getRecId());
            }
            for (EngineModels.PredictionRecord r : store.listPredictions(pid)) {
                if (r.getId() != null && !known.contains(r.getId())) {
                    predictionRecordService.upsertFromPrediction(r, store.predictionArchiveJson(pid, r.getId()));
                }
            }
        } catch (Exception e) {
            log.warn("预测记录清单回填失败: projectId={}", pid, e);
        }
    }

    /* ---------- 建模任务 ---------- */

    /** 解析「选择已有模型」的取值:模型成果id,或 lib:&lt;文件库索引id&gt;。
     *  模型成果登记时交付Excel已同步进项目文件库;库内文件在下拉中带 lib: 前缀,
     *  这里统一还原为父模型视图,供TC27更新任务创建时做路线校验与数据预填。 */
    private EngineModels.ModelAsset resolveParentModelAsset(String pid, String modelId) throws java.io.IOException {
        if (modelId == null || modelId.trim().isEmpty()) return null;
        if (modelId.startsWith("lib:")) {
            try {
                long libId = Long.parseLong(modelId.substring(4));
                FileLibraryEntity e = fileLibraryMetaService.queryById(libId);
                if (e == null || e.getPath() == null || !"model".equals(e.getCategory())) return null;
                File f = new File(e.getPath());
                if (!f.isFile() && fileBackupService != null) {
                    // 重新部署覆盖 project/ 后文件库副本同样丢失:从 IginX 分块备份恢复
                    try { f = fileBackupService.resolve(e); } catch (Exception ignore) { }
                }
                if (!f.isFile()) return null;
                EngineModels.ModelAsset m = new EngineModels.ModelAsset();
                m.setId(modelId);
                m.setProjectId(pid);
                m.setName(e.getName());
                m.setDeliveryWorkbookFile(f.getAbsolutePath());
                m.setRoute(e.getKind() != null && e.getKind().contains("瞬态")
                        ? "瞬态时刻方程" : "稳态方程");
                return m;
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        for (EngineModels.ModelAsset a : store.listModels(pid)) {
            if (modelId.equals(a.getId())) return a;
        }
        return null;
    }

    @ApiOperation("创建稳态试车建模任务")
    @PostMapping("/projects/{pid}/tasks")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> createTask(@PathVariable("pid") String pid,
                                                        @RequestBody Map<String, Object> body) {
        try {
            EngineModels.EngineProject p = store.getProject(pid);
            String denied = accessDenied(p);
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = new EngineModels.ModelingTask();
            t.setProjectId(pid);
            t.setKind((String) body.getOrDefault("kind", "steady"));
            t.setName((String) body.getOrDefault("name", "稳态建模任务"));
            t.setRoute((String) body.getOrDefault("route", "steady"));
            t.setRunId((String) body.getOrDefault("runId", "WB_01"));
            // 过渡态试车建模入口标记(仅影响业务页呈现与运行记录类型;执行合同与稳态一致)
            Object tmFlag = body.get("transientMode");
            t.setTransientMode(Boolean.TRUE.equals(tmFlag) || "true".equalsIgnoreCase(String.valueOf(tmFlag)));
            t.setStatus(EngineModels.ModelingTask.ST_READY);
            if ("flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())
                    || "evolution".equals(t.getKind())) {
                // F3飞参建模(F-04/F-05)与自演化(F-06):父模型来源与路线;确认/执行阶段逐项校验
                t.setName((String) body.getOrDefault("name",
                        "flight_steady".equals(t.getKind()) ? "稳态飞参建模任务"
                                : "flight_transient".equals(t.getKind()) ? "过渡态飞参建模任务" : "模型自演化任务"));
                Object ps = body.get("parentSource");
                t.setParentSource(ps == null ? "2p4" : String.valueOf(ps));
                Object pr = body.get("parentRoute");
                t.setParentRoute(pr == null ? "steady" : String.valueOf(pr));
                Object pmId = body.get("parentModelId");
                if (pmId != null && !String.valueOf(pmId).isEmpty()) {
                    t.setParentModelId(String.valueOf(pmId));
                }
                Object eid = body.get("f3EngineId");
                t.setF3EngineId(eid == null || String.valueOf(eid).isEmpty() ? p.getEngineId() : String.valueOf(eid));
                Object sid = body.get("f3SortieId");
                t.setF3SortieId(sid == null || String.valueOf(sid).isEmpty() ? "SORTIE-01" : String.valueOf(sid));
                Object dm = body.get("dataMethod");
                t.setDataMethod(dm == null ? "steady_only" : String.valueOf(dm));
                Object rs = body.get("regularizationStrength");
                if (rs instanceof Number) t.setRegularizationStrength(((Number) rs).doubleValue());
                t.setMessage("待上传飞参训练Excel(Data表)");
                return Result.success(store.saveTask(t));
            }
            if ("transient_update".equals(t.getKind())) {
                // TC27瞬态更新(F-03):父模型须为TC27组合稳态模型,计算路径一致
                t.setName((String) body.getOrDefault("name", "新增试车瞬态更新任务"));
                Object upId = body.get("upstreamModelId");
                if (upId == null || String.valueOf(upId).isEmpty()) {
                    return Result.error("请选择上游TC27组合稳态模型");
                }
                EngineModels.ModelAsset parent = resolveParentModelAsset(pid, String.valueOf(upId));
                if (parent != null) ensureModelDeliveryFile(pid, parent);
                if (parent == null || parent.getDeliveryWorkbookFile() == null
                        || !new File(parent.getDeliveryWorkbookFile()).isFile()) {
                    return Result.error("上游模型缺少交付Excel,不能作为TC27瞬态更新基础(已尝试从IginX备份恢复,失败;详情见服务端日志)");
                }
                if (!"瞬态时刻方程".equals(parent.getRoute())) {
                    return Result.error("计算路径与上游父模型不一致:TC27瞬态更新的父模型须为「瞬态时刻方程」路线");
                }
                t.setTransientUpstreamModelId(parent.getId());
                t.setTransientUpstreamFile(parent.getDeliveryWorkbookFile());
                Object sm = body.get("selectionMode");
                t.setSelectionMode(sm == null ? "automatic" : String.valueOf(sm));
                Object eo = body.get("estimationOptions");
                if (eo instanceof Map) {
                    Map<String, Object> eoMap = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> en : ((Map<String, Object>) eo).entrySet()) {
                        eoMap.put(en.getKey(), en.getValue());
                    }
                    t.setEstimationOptions(eoMap);
                }
                t.setMessage("待上传瞬态训练历程");
                return Result.success(store.saveTask(t));
            }
            if ("steady_update".equals(t.getKind())) {
                // TC27稳态更新(F-02):必需上游父模型(交付Excel)与新增历程;方法I/II独立保存
                t.setName((String) body.getOrDefault("name", "新增试车稳态更新任务"));
                t.setUpdateMethod((String) body.getOrDefault("updateMethod", "II"));
                Object inc = body.get("includeSmallHistory");
                t.setIncludeSmallHistory(inc != null && Boolean.parseBoolean(String.valueOf(inc)));
                String upstreamModelId = (String) body.get("upstreamModelId");
                if (upstreamModelId == null || upstreamModelId.isEmpty()) {
                    return Result.error("请选择上游TC24父模型");
                }
                EngineModels.ModelAsset parent = resolveParentModelAsset(pid, upstreamModelId);
                if (parent != null) ensureModelDeliveryFile(pid, parent);
                if (parent == null || parent.getDeliveryWorkbookFile() == null
                        || !new File(parent.getDeliveryWorkbookFile()).isFile()) {
                    return Result.error("上游父模型缺少交付Excel,不能作为TC27更新基础(已尝试从IginX备份恢复,失败;详情见服务端日志)");
                }
                // 计算路径必须与上游父模型一致(Excel manifest 会硬校验,提前到创建时拦截)
                String parentRoute = "稳态方程".equals(parent.getRoute()) ? "steady"
                        : "瞬态时刻方程".equals(parent.getRoute()) ? "transient_instant" : null;
                String reqRoute = (String) body.getOrDefault("route", parentRoute);
                if (parentRoute == null) {
                    return Result.error("上游父模型的计算路径无法识别,不能作为TC27更新基础");
                }
                if (!parentRoute.equals(reqRoute)) {
                    return Result.error("计算路径与上游父模型不一致:父模型为「" + parent.getRoute()
                            + "」,请选择一致的计算路径");
                }
                t.setRoute(parentRoute);
                t.setUpstreamModelId(upstreamModelId);
                t.setUpstreamModelFile(parent.getDeliveryWorkbookFile());
                t.setMessage("待上传原均值与新增试车历程");
                EngineModels.ModelingTask saved = store.saveTask(t);
                prefillUpdateFiles(pid, saved, parent);
                return Result.success(store.saveTask(saved));
            }
            t.setMessage("待上传数据");
            return Result.success(store.saveTask(t));
        } catch (IOException e) {
            return Result.error("创建任务失败: " + e.getMessage());
        }
    }

    @ApiOperation("上传任务数据(训练必选/测试可选,kind=training|test)")
    @PostMapping("/projects/{pid}/tasks/{tid}/files")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> uploadFiles(@PathVariable("pid") String pid,
                                                         @PathVariable("tid") String tid,
                                                         @RequestParam("kind") String kind,
                                                         @RequestParam("file") MultipartFile file) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            File dir = new File(store.taskWorkDir(pid, tid), "input");
            if (!dir.exists() && !dir.mkdirs()) return Result.error("无法创建输入目录");
            String safe = file.getOriginalFilename() == null ? "data.xlsx"
                    : new File(file.getOriginalFilename()).getName();
            File dest = new File(dir, safe);
            if (dest.exists()) dest.delete(); // 重新上传=覆盖更新
            file.transferTo(dest);
            if ("test".equals(kind)) {
                t.setTestFile(dest.getAbsolutePath());
            } else if ("identification".equals(kind)) {
                t.setIdentificationFile(dest.getAbsolutePath());
            } else if ("validation".equals(kind)) {
                t.setValidationFile(dest.getAbsolutePath());
            } else if ("history".equals(kind)) {
                t.setHistoryFile(dest.getAbsolutePath());
            } else if ("historyTest".equals(kind)) {
                t.setHistoryTestFile(dest.getAbsolutePath());
            } else {
                t.setTrainingFile(dest.getAbsolutePath());
            }
            String kindTxt = "test".equals(kind) ? "原测试集"
                    : "identification".equals(kind) ? "飞参训练数据"
                    : "validation".equals(kind) ? "独立测试数据"
                    : "history".equals(kind) ? "新增训练历程"
                    : "historyTest".equals(kind) ? "新增测试历程" : "原训练均值";
            // 合同校验:原训练均值必须含 point_id 列(常见错误是把历程文件传到均值位置)
            if ("training".equals(kind) && !excelHasColumn(dest, "point_id")) {
                if (!dest.delete()) log.warn("校验失败清理文件失败: {}", dest);
                return Result.error("上传的文件不是稳态均值Excel(缺少 point_id 列)。"
                        + "原训练均值=每行一个工况;如果您上传的是试车历程(每行一个时刻),"
                        + "请改放到「新增训练历程」位置。");
            }
            t.setMessage("已上传" + kindTxt + ": " + safe);
            // 自动沉淀进项目数据文件库(说明书2.3: 数据是项目级资产)
            try {
                FileLibraryEntity entry = new FileLibraryEntity();
                entry.setProjectId(pid);
                entry.setCategory("data");
                entry.setRefId(tid); // 回指任务:任务输入数据缺失时按此从IginX分块备份恢复
                entry.setKind(kindTxt);
                registerLibraryEntry(entry, dest, kindTxt);
            } catch (Exception ex) {
                log.warn("任务上传自动入库失败(不影响任务): {}", safe, ex);
            }
            return Result.success(store.saveTask(t));
        } catch (Exception e) {
            log.error("上传任务数据失败", e);
            return Result.error("上传失败: " + e.getMessage());
        }
    }

    /* ---------- 项目文件库(数据/模型两类;索引入IginX SQL分页,本体在<workdir>/files/,IginX分块备份) ---------- */

    @Autowired
    private com.tsinghua.engine.FileLibraryMetaService fileLibraryMetaService;

    @Autowired
    private com.tsinghua.engine.FileBackupService fileBackupService;

    private File fileLibraryDir(String pid, String category) throws IOException {
        EngineModels.EngineProject p = store.getProject(pid);
        if (p == null || p.getWorkdir() == null || p.getWorkdir().isEmpty()) {
            throw new IOException("项目不存在或工作目录未配置: " + pid);
        }
        File dir = new File(new File(p.getWorkdir()), "files/" + category);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建文件库目录: " + dir);
        return dir;
    }

    private static String fileExt(String name) {
        int i = name == null ? -1 : name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase();
    }

    private static String sha8Hex(byte[] bytes) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.substring(0, 8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 登记索引行(sha256前8位)+IginX分块备份;由各入库调用方复用。 */
    private void registerLibraryEntry(FileLibraryEntity entry, File file, String kindLabel) throws Exception {
        byte[] bytes = Files.readAllBytes(file.toPath());
        entry.setName(file.getName());
        entry.setPath(file.getAbsolutePath());
        entry.setSize(file.length());
        entry.setExt(fileExt(file.getName()));
        entry.setSha256(sha8Hex(bytes));
        entry.setKind(kindLabel == null ? entry.getKind() : kindLabel);
        fileLibraryMetaService.register(entry);
        if (fileBackupService != null) fileBackupService.backup(entry, file);
    }

    @ApiOperation("文件库分页列表(数据/模型;SQL分页,非admin仅本人)")
    @GetMapping("/projects/{pid}/files/page")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> fileList(@PathVariable("pid") String pid,
                                                @RequestParam(value = "category", required = false) String category,
                                                @RequestParam(value = "name", required = false) String name,
                                                @RequestParam(value = "kind", required = false) String kind,
                                                @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum,
                                                @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", fileLibraryMetaService.queryPage(category, name, kind, pageNum, pageSize));
        out.put("total", fileLibraryMetaService.countPage(category, name, kind));
        out.put("pageNum", pageNum);
        out.put("pageSize", pageSize);
        Object rowsObj = out.get("rows");
        if (rowsObj instanceof List) {
            migrateLegacyExampleKind((List<FileLibraryEntity>) rowsObj);
        }
        return Result.success(out);
    }

    /** 历史项目文件库的示例标签迁移:prediction_input.xlsx 早期标成「示例·自演化输入(Stage4)」,
     *  实际只有 8 列飞行条件(无 Ng/Np/Pt3_eq/Tt45/sample_id),是 Stage4 预测工况输入,
     *  拿它当自演化 measurementFile 必被列合同拒绝。新项目由 provisionExampleLibrary 直接写新标签,
     *  老项目只能在读清单时命中旧文案再改,避免用户继续被名字误导。 */
    @SuppressWarnings("unchecked")
    private void migrateLegacyExampleKind(List<FileLibraryEntity> rows) {
        if (rows == null || rows.isEmpty()) return;
        for (FileLibraryEntity e : rows) {
            if (e == null || e.getName() == null || e.getKind() == null) continue;
            if (!"prediction_input.xlsx".equalsIgnoreCase(e.getName())) continue;
            if (!e.getKind().contains("自演化输入")) continue;
            try {
                e.setKind("示例·Stage4预测工况输入(非辨识数据)");
                fileLibraryMetaService.save(e);
                log.info("示例条目标签迁移: id={} prediction_input.xlsx 旧标签已改为预测工况输入", e.getId());
            } catch (Exception ex) {
                log.warn("示例条目标签迁移失败(忽略): {}", ex.getMessage());
            }
        }
    }

    @ApiOperation("上传文件入库(data类仅.xlsx/.xls;model类不限格式)")
    @PostMapping("/projects/{pid}/files")
    @RequirePermission(Permission.CREATE)
    public Result<FileLibraryEntity> fileUpload(@PathVariable("pid") String pid,
                                                @RequestParam("file") MultipartFile file,
                                                @RequestParam(value = "category", defaultValue = "data") String category,
                                                @RequestParam(value = "kind", required = false) String kind) {
        try {
            if (!"data".equals(category) && !"model".equals(category)) {
                return Result.error("category须为data或model");
            }
            String ext = fileExt(file.getOriginalFilename());
            if ("data".equals(category) && !"xlsx".equals(ext) && !"xls".equals(ext)) {
                return Result.error("数据文件仅支持 .xlsx/.xls(建模合同输入)");
            }
            File dir = fileLibraryDir(pid, category);
            String safe = file.getOriginalFilename() == null
                    ? ("file." + ext) : new File(file.getOriginalFilename()).getName();
            File dest = new File(dir, safe);
            if (dest.exists()) dest.delete(); // 同名覆盖更新
            file.transferTo(dest);
            FileLibraryEntity entry = new FileLibraryEntity();
            entry.setProjectId(pid);
            entry.setCategory(category);
            entry.setKind(kind == null || kind.isEmpty()
                    ? ("model".equals(category) ? "模型文件" : "数据文件") : kind);
            registerLibraryEntry(entry, dest, entry.getKind());
            return Result.success(entry);
        } catch (Exception e) {
            log.error("文件入库失败", e);
            return Result.error("文件入库失败: " + e.getMessage());
        }
    }

    /** 交付examples示例文件 → 项目文件库 初始化映射:{examples相对路径, category, kind类型标签}。
     *  只挑各建模任务用作输入/父模型的小体积交付与数据文件;kind以"示例·"开头,前端下拉按类型筛选;
     *  入库文件保留原始名称,不做中文重命名(文件身份与程序侧引用保持一致)。 */
    private static final String[][] EXAMPLE_LIBRARY_FILES = {
        {"F3/raw_training/flight_data_3p1_identification_history.xlsx", "data", "示例·飞参训练数据(F3)"},
        {"F3/raw_test/flight_data_3p1_independent_validation_history.xlsx", "data", "示例·飞参独立测试(F3)"},
        {"TC24/TestData/three_component/tc24_training_means.xlsx", "data", "示例·稳态试车训练均值(TC24)"},
        {"TC24/TestData/three_component/tc24_test_means.xlsx", "data", "示例·稳态试车检验均值(TC24)"},
        {"TC27/TestData/three_component/tc27_training_history.xlsx", "data", "示例·试车训练历程(TC27)"},
        {"TC27/TestData/three_component/tc27_test_history.xlsx", "data", "示例·试车检验历程(TC27)"},
        // prediction_input 只有 8 列飞行条件(无 Ng/Np/Pt3_eq/Tt45/sample_id),是 Stage4 预测工况,
        // 不能当自演化(辨识)的 measurementFile;标签不得写成"自演化输入",否则用户必选错
        {"Stage4/prediction_input.xlsx", "data", "示例·Stage4预测工况输入(非辨识数据)"},
        {"F3/TF_R002_continuous/steady_model.xlsx", "model", "示例·瞬态稳态载体模型(F3瞬态父模型)"},
        {"F3/TF_R002_continuous/flight_transient_model.xlsx", "model", "示例·瞬态组合模型交付(F3)"},
        {"F3/R042_B1/delivery/model.xlsx", "model", "示例·稳态飞参模型交付(F3)"},
        {"TC24/MiddleData/three_component/steady_model_2p4_delivery/2p4_deterministic_steady.xlsx", "model", "示例·2p4稳态参数化交付(TC24稳态父模型)"},
        {"TC24/MiddleData/three_component/steady_model_2p4_delivery/2p4_deterministic_transient_instant.xlsx", "model", "示例·2p4瞬态参数化交付(TC24)"},
        {"TC24/posterior_B/posterior_b.xlsx", "model", "示例·UQ后验交付B(TC24)"},
        {"TC24/posterior_C/posterior_c.xlsx", "model", "示例·UQ后验交付C(TC24)"},
        {"TC27/TC27_UI_R065_20260928/full_ti_ii_01/MiddleData/tc27_deterministic_transient_instant_II.xlsx", "model", "示例·瞬态时刻模型交付(TC27)"},
        {"Stage4/evolution02/s001/model/delivery/model.xlsx", "model", "示例·架次模型交付(自演化)"},
        {"Stage4/prediction_models/hold/steady_model.xlsx", "model", "示例·预测载体模型-沿用(自演化)"},
        {"Stage4/prediction_models/trend/steady_model.xlsx", "model", "示例·预测载体模型-趋势(自演化)"}
    };
    private static final String EXAMPLE_CLASSPATH = "matlab/delivery/examples/";

    /** 交付树根可配置解析(engine.r06.root):配置磁盘路径时 examples 优先从该目录读取。 */
    @Autowired(required = false)
    private com.tsinghua.engine.DeliveryTreeLocator deliveryTree;

    /** 创建项目时把examples示例文件按类型复制入项目文件库(kind带"示例·"前缀;幂等:同名跳过;
     *  文件名保留examples原始名称,不重命名)。 */
    private void provisionExampleLibrary(String pid) throws java.io.IOException {
        int n = 0;
        for (String[] m : EXAMPLE_LIBRARY_FILES) {
            String destName = new File(m[0]).getName();
            File dest = new File(fileLibraryDir(pid, m[1]), destName);
            if (dest.isFile()) { syncExampleKind(pid, m[1], destName, m[2], dest); n++; continue; }
            byte[] data = readExampleResource(EXAMPLE_CLASSPATH + m[0]);
            if (data == null) { log.warn("示例文件缺失,跳过: {}", m[0]); continue; }
            try {
                if (!dest.getParentFile().exists() && !dest.getParentFile().mkdirs()) {
                    throw new java.io.IOException("无法创建文件库目录");
                }
                java.nio.file.Files.write(dest.toPath(), data);
                FileLibraryEntity entry = new FileLibraryEntity();
                entry.setProjectId(pid);
                entry.setCategory(m[1]);
                entry.setKind(m[2]);
                registerLibraryEntry(entry, dest, m[2]);
                n++;
            } catch (Exception e) {
                log.warn("示例文件入库失败: {} -> {}", m[0], e.getMessage());
            }
        }
        log.info("项目文件库示例初始化完成: project={} 条目={}/{}", pid, n, EXAMPLE_LIBRARY_FILES.length);
    }

    /** 文件已在库里的分支:仅纠正「同项目同路径」示例条目的 kind 文案。
     *  历史项目(如 prediction_input 曾标"示例·自演化输入")不会因常量改文案而自动更新,
     *  而旧标签会直接导致用户把预测工况当辨识输入选错;
     *  用绝对路径相等做项目隔离,避免跨项目同名文件被误改。 */
    private void syncExampleKind(String pid, String category, String fileName, String kind, File dest) {
        try {
            String abs = dest.getAbsolutePath().replace('\\', '/');
            java.util.List<FileLibraryEntity> rows = fileLibraryMetaService.queryPage(category, fileName, null, null, null);
            for (FileLibraryEntity e : rows) {
                if (e == null || e.getName() == null || !fileName.equalsIgnoreCase(e.getName())) continue;
                if (e.getPath() == null || !abs.equalsIgnoreCase(e.getPath().replace('\\', '/'))) continue;
                if (kind.equals(e.getKind())) continue;
                String old = e.getKind();
                e.setKind(kind);
                fileLibraryMetaService.save(e);
                log.info("示例条目标签修正: project={} file={} {} -> {}", pid, fileName, old, kind);
            }
        } catch (Exception e) {
            log.warn("示例条目标签同步失败(忽略): {} -> {}", fileName, e.getMessage());
        }
    }

    /** 读取classpath交付examples文件:优先文件系统目录(IDE/解包运行),兜底jar内条目(部署运行)。 */
    private byte[] readExampleResource(String rel) {
        // 配置的磁盘交付树(engine.r06.root)优先于内置资源
        if (deliveryTree != null && rel.startsWith(EXAMPLE_CLASSPATH)) {
            File extExamples = deliveryTree.examplesDir();
            if (extExamples != null) {
                File f = new File(extExamples, rel.substring(EXAMPLE_CLASSPATH.length()));
                if (f.isFile()) {
                    try { return java.nio.file.Files.readAllBytes(f.toPath()); } catch (Exception ignore) { }
                }
            }
        }
        String[] roots = {
                "datamodelgov-server/src/main/resources/",
                "src/main/resources/",
                "target/classes/",
                "datamodelgov-server/target/classes/"
        };
        for (String r : roots) {
            File f = new File(r + rel);
            if (f.isFile()) {
                try { return java.nio.file.Files.readAllBytes(f.toPath()); } catch (Exception ignore) { }
            }
        }
        // jar运行:从datamodelgov-server*.jar中按条目名读取
        try (java.util.stream.Stream<java.nio.file.Path> roots2 = java.nio.file.Files.walk(
                java.nio.file.Paths.get("").toAbsolutePath(), 3)) {
            java.nio.file.Path jar = roots2.filter(pp -> pp.getFileName() != null
                            && pp.getFileName().toString().startsWith("datamodelgov-server")
                            && pp.getFileName().toString().endsWith(".jar"))
                    .findFirst().orElse(null);
            if (jar != null) {
                try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
                    for (String prefix : new String[]{"BOOT-INF/classes/", ""}) {
                        java.util.jar.JarEntry en = jf.getJarEntry(prefix + rel);
                        if (en != null) {
                            try (java.io.InputStream in = jf.getInputStream(en)) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                                return bos.toByteArray();
                            }
                        }
                    }
                }
            }
        } catch (Exception ignore) { }
        return null;
    }

    @ApiOperation("删除文件库条目(含本地文件与IginX备份)")
    @DeleteMapping("/projects/{pid}/files/{id}")
    @RequirePermission(Permission.DELETE)
    public Result<Boolean> fileDelete(@PathVariable("pid") String pid,
                                      @PathVariable("id") Long id) {
        try {
            FileLibraryEntity e = fileLibraryMetaService.queryById(id);
            if (e == null) return Result.error("文件库条目不存在");
            if (fileBackupService != null) fileBackupService.deleteBackup(e);
            File local = new File(e.getPath());
            if (local.isFile() && !local.delete()) log.warn("本地文件删除失败: {}", e.getPath());
            return Result.success(fileLibraryMetaService.delete(id));
        } catch (Exception e) {
            return Result.error("删除失败: " + e.getMessage());
        }
    }

    @ApiOperation("文件内容预览(xlsx解析表头+前100行;其它格式返回元信息)")
    @GetMapping("/projects/{pid}/files/{id}/preview")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> filePreview(@PathVariable("pid") String pid,
                                                   @PathVariable("id") Long id) {
        try {
            FileLibraryEntity e = fileLibraryMetaService.queryById(id);
            if (e == null) return Result.error("文件库条目不存在");
            File f = fileBackupService.resolve(e);
            return Result.success(previewFileMap(f, e.getName(), e.getExt(), e.getSize(), e.getSha256()));
        } catch (Exception e) {
            log.error("文件预览失败", e);
            return Result.error("预览失败: " + e.getMessage());
        }
    }

    @ApiOperation("任务直传文件预览(kind=identification|validation|test;xlsx解析表头+前100行)")
    @GetMapping("/projects/{pid}/tasks/{tid}/file-preview")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> taskFilePreview(@PathVariable("pid") String pid,
                                                       @PathVariable("tid") String tid,
                                                       @RequestParam("kind") String kind) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String path = "test".equals(kind) ? t.getTestFile()
                    : "validation".equals(kind) ? t.getValidationFile() : t.getIdentificationFile();
            if (path == null || path.trim().isEmpty()) return Result.error("该任务尚未提供此文件");
            File f = new File(path);
            if (!f.isFile()) return Result.error("文件不存在: " + f.getName());
            String name = f.getName();
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
            Map<String, Object> out = previewFileMap(f, name, ext, f.length(), null);
            out.put("source", "task");
            return Result.success(out);
        } catch (Exception e) {
            log.error("任务文件预览失败", e);
            return Result.error("预览失败: " + e.getMessage());
        }
    }

    /** 文件内容预览公共实现:xlsx解析Data表(缺省首表)表头+前100行;其它格式返回元信息。 */
    private Map<String, Object> previewFileMap(File f, String name, String ext, Long size, String sha256) throws IOException {
        return previewFileMap(f, name, ext, size, sha256, null);
    }

    /** sheetName 为空时按 Data/数据 优先选页;指定时按名称精确匹配(找不到回退默认选择)。 */
    private Map<String, Object> previewFileMap(File f, String name, String ext, Long size, String sha256,
                                               String sheetName) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fileName", name);
        out.put("ext", ext);
        out.put("size", size);
        out.put("sha256", sha256);
        if ("xlsx".equals(ext) || "xls".equals(ext)) {
            DataFormatter fmt = new DataFormatter();
            try (InputStream in = Files.newInputStream(f.toPath()); Workbook wb = WorkbookFactory.create(in)) {
                List<String> names = new ArrayList<>();
                for (int i = 0; i < wb.getNumberOfSheets(); i++) names.add(wb.getSheetName(i));
                Sheet sheet = null;
                if (sheetName != null && !sheetName.trim().isEmpty()) {
                    for (int i = 0; i < wb.getNumberOfSheets(); i++) {
                        if (sheetName.equals(wb.getSheetName(i))) { sheet = wb.getSheetAt(i); break; }
                    }
                }
                for (int i = 0; sheet == null && i < wb.getNumberOfSheets(); i++) {
                    String n = wb.getSheetName(i);
                    if ("Data".equalsIgnoreCase(n) || "数据".equals(n)) { sheet = wb.getSheetAt(i); break; }
                }
                if (sheet == null) sheet = wb.getSheetAt(0);
                out.put("sheetNames", names);
                out.put("sheet", sheet.getSheetName());
                List<String> headers = new ArrayList<>();
                Row hr = sheet.getRow(0);
                if (hr != null) {
                    for (int c = 0; c < Math.min(hr.getLastCellNum(), 40); c++) {
                        headers.add(fmt.formatCellValue(hr.getCell(c)).trim());
                    }
                }
                out.put("headers", headers);
                List<List<String>> rows = new ArrayList<>();
                int total = sheet.getLastRowNum();
                for (int r = 1; r <= Math.min(total, 100); r++) {
                    Row row = sheet.getRow(r);
                    List<String> vals = new ArrayList<>();
                    for (int c = 0; c < headers.size(); c++) {
                        vals.add(row == null ? "" : fmt.formatCellValue(row.getCell(c)).trim());
                    }
                    rows.add(vals);
                }
                out.put("rows", rows);
                out.put("totalRows", total);
            }
        } else {
            out.put("binary", true);
            if ("json".equals(ext)) {
                String content = com.tsinghua.matlab.MatlabCharset.read(f.toPath());
                out.put("jsonPreview", content.length() > 4096 ? content.substring(0, 4096) + "...(截断)" : content);
            }
        }
        return out;
    }

    @ApiOperation("从项目文件库带入任务数据(data类)")
    @PostMapping("/projects/{pid}/tasks/{tid}/files/from-library")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> useLibraryFile(@PathVariable("pid") String pid,
                                                            @PathVariable("tid") String tid,
                                                            @RequestParam("kind") String kind,
                                                            @RequestParam("fileId") Long fileId) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            FileLibraryEntity e = fileLibraryMetaService.queryById(fileId);
            if (e == null) {
                return Result.error("文件库条目不存在,请重新从下拉选择");
            }
            if (!"data".equals(e.getCategory())) {
                // 模型交付是 model 类,不是训练数据:它应在下游任务的「选择已有模型」里指定为父模型,
                // 而不是从训练数据槽位带入。给出明确指引,避免用户把两者混用。
                if ("model".equals(e.getCategory())) {
                    return Result.error("选中的是「模型成果」而非训练数据:模型成果用于下游任务的「选择已有模型」(作为父模型),"
                            + "请到该下拉里选它;本槽位只接收试车/训练/历程等数据文件(.xlsx)。");
                }
                return Result.error("文件库条目不是数据类文件,本槽位只接收训练/测试/历程等数据Excel");
            }
            File src = fileBackupService.resolve(e);
            File dir = new File(store.taskWorkDir(pid, tid), "input");
            if (!dir.exists() && !dir.mkdirs()) return Result.error("无法创建输入目录");
            File destFile = new File(dir, e.getName());
            Files.copy(src.toPath(), destFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String path = destFile.getAbsolutePath();
            if ("test".equals(kind)) {
                t.setTestFile(path);
            } else if ("identification".equals(kind)) {
                t.setIdentificationFile(path);
            } else if ("validation".equals(kind)) {
                t.setValidationFile(path);
            } else if ("history".equals(kind)) {
                t.setHistoryFile(path);
            } else if ("historyTest".equals(kind)) {
                t.setHistoryTestFile(path);
            } else {
                t.setTrainingFile(path);
            }
            t.setMessage("已从项目文件库带入: " + e.getName());
            return Result.success(store.saveTask(t));
        } catch (Exception e) {
            log.error("从文件库带入失败", e);
            return Result.error("带入失败: " + e.getMessage());
        }
    }

    /** 校验xlsx第一个工作表表头是否包含指定列(DataFormatter转字符串,大小写不敏感)。 */
    private boolean excelHasColumn(File xlsx, String columnName) {
        try (InputStream in = Files.newInputStream(xlsx.toPath()); Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            Row hr = sheet.getRow(0);
            if (hr == null) return false;
            DataFormatter fmt = new DataFormatter();
            for (int c = 0; c < hr.getLastCellNum(); c++) {
                if (columnName.equalsIgnoreCase(fmt.formatCellValue(hr.getCell(c)).trim())) return true;
            }
            return false;
        } catch (Exception e) {
            log.warn("表头校验读取失败: {}", xlsx, e);
            return true; // 读取失败不阻断,交由算法侧报具体错误
        }
    }

    @ApiOperation("发起辨识(F-01: Start_TC24_00_Offline,task=identify)")
    @PostMapping("/projects/{pid}/tasks/{tid}/run")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> runTask(@PathVariable("pid") String pid,
                                                     @PathVariable("tid") String tid) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            boolean f3Family = "flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())
                    || "evolution".equals(t.getKind());
            if (!f3Family && (t.getTrainingFile() == null || t.getTrainingFile().isEmpty())) {
                return Result.error("请先上传训练数据");
            }
            if ("flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())) {
                // F3 B阶段: 需A阶段确认凭据
                if (t.getConfirmationFile() == null || t.getConfirmationFile().isEmpty()) {
                    return Result.error("请先完成数据意图确认,再执行建模");
                }
                return Result.success(f3FlightService.run(t));
            }
            if ("evolution".equals(t.getKind())) {
                // F-06 自演化整批执行(适配器内逐架次自动确认,无需A阶段凭据);
                // 测量Excel是合同必填,登记后即READY,这里前置拦截避免无文件任务进入RUNNING后才失败
                if (t.getIdentificationFile() == null || t.getIdentificationFile().trim().isEmpty()) {
                    return Result.error("请先上传/带入架次试车测量Excel(Data表),再整批执行");
                }
                return Result.success(f3FlightService.run(t));
            }
            if ("transient_update".equals(t.getKind())) {
                if (t.getTransientUpstreamFile() == null) return Result.error("缺少上游TC27组合稳态模型");
                if (t.getHistoryFile() == null || t.getHistoryFile().isEmpty()) {
                    return Result.error("请先上传瞬态训练历程Excel");
                }
                if (t.getPrepMessage() == null || t.getPrepMessage().isEmpty()) {
                    return Result.error("请先完成数据准备(事件选段+05),再执行辨识");
                }
                return Result.success(tc24Service.startTc27TransientRun(t));
            }
            if ("steady_update".equals(t.getKind())) {
                // TC27执行:须先完成05预览(prepMessage非空),再execute跑06
                if (t.getUpstreamModelFile() == null) return Result.error("缺少上游TC24父模型");
                if (t.getHistoryFile() == null || t.getHistoryFile().isEmpty()) {
                    return Result.error("请先上传新增试车历程");
                }
                if (t.getPrepMessage() == null || t.getPrepMessage().isEmpty()) {
                    return Result.error("请先完成数据准备(05预览),再执行更新");
                }
                return Result.success(tc24Service.startTc27Run(t));
            }
            // 不再按状态拦截重复发起:停止受理即落终态后允许立刻重新辨识,
            // 旧执行由运行代数守卫过期,不会写回覆盖新一次运行
            tc24Service.runIdentification(t);
            return Result.success(t);
        } catch (IOException e) {
            log.error("发起辨识失败", e);
            return Result.error("发起辨识失败: " + e.getMessage());
        }
    }

    @ApiOperation("任务状态(含日志尾部)")
    @GetMapping("/projects/{pid}/tasks/{tid}/status")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> taskStatus(@PathVariable("pid") String pid,
                                                  @PathVariable("tid") String tid) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            // F3通道UQ陈旧状态对账:服务重启后 uqStatus 停在执行态而 running 登记丢失,
            // 前端会永远显示"执行中"并无限轮询——读取状态时顺手重置为失败态(会话中断)
            if ("evolution".equals(t.getKind()) || "flight_steady".equals(t.getKind())) {
                f3FlightService.reconcileStaleUq(t);
            } else {
                tc24Service.reconcileStaleUq(t);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("task", t);
            // F3/自演化任务的运行日志在 F3FlightService 缓冲中,稳态/TC27 在 Tc24Service;按非空取用
            java.util.List<String> tail = tc24Service.logTail(tid);
            if (tail == null || tail.isEmpty()) tail = f3FlightService.logTail(tid);
            out.put("logTail", tail);
            return Result.success(out);
        } catch (IOException e) {
            return Result.error("读取任务失败: " + e.getMessage());
        }
    }

    /**
     * 任务档案缺失时的运行记录降级视图:从 IginX 运行记录行(engine_task_records)还原任务摘要。
     * 仅用于展示(状态/时间/最近说明),后续执行类动作会因档案缺失照常报错拦截;记录行也不在档返回 null。
     */
    private EngineModels.ModelingTask stubFromRecord(String pid, String tid) {
        try {
            com.tsinghua.entity.EngineTaskRecordEntity row = taskRecordService.queryByKey(pid, tid);
            if (row == null) return null;
            EngineModels.ModelingTask t = new EngineModels.ModelingTask();
            t.setId(row.getTaskId());
            t.setProjectId(pid);
            t.setKind(row.getKind());
            t.setName(row.getName());
            t.setRunId(row.getRunId());
            t.setStatus(row.getStatus() == null ? EngineModels.ModelingTask.ST_READY : row.getStatus());
            t.setErrorKind(row.getErrorKind());
            t.setTransientMode("1".equals(row.getTransientMode()));
            t.setCreatedAt(row.getCreateTime());
            t.setStartedAt(row.getStartTime());
            t.setFinishedAt(row.getEndTime());
            t.setMessage("任务档案缺失(重新部署或工作目录变更导致);以下为运行记录摘要。"
                    + (row.getMessage() == null ? "" : " | 最近运行: " + row.getMessage()));
            return t;
        } catch (Exception e) {
            log.warn("运行记录降级读取失败: projectId={} taskId={}", pid, tid, e);
            return null;
        }
    }

    @ApiOperation("数据准备(F-01 preview:解析工况与分组,真实MATLAB执行)")
    @PostMapping("/projects/{pid}/tasks/{tid}/prepare")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> prepareTask(@PathVariable("pid") String pid,
                                                         @PathVariable("tid") String tid) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            boolean f3Family = "flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())
                    || "evolution".equals(t.getKind());
            if (!f3Family && (t.getTrainingFile() == null || t.getTrainingFile().isEmpty())) {
                return Result.error("请先上传训练数据");
            }
            if ("flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())) {
                // F3 A阶段: 数据意图确认(禁父模型);必需训练飞参Excel
                if (t.getIdentificationFile() == null || t.getIdentificationFile().isEmpty()) {
                    return Result.error("请先上传飞参训练Excel(Data表)");
                }
                return Result.success(f3FlightService.prepare(t));
            }
            if ("evolution".equals(t.getKind())) {
                // F-06 自演化:准备=check(输入/父依赖核验,不计算)
                if (t.getIdentificationFile() == null || t.getIdentificationFile().isEmpty()) {
                    return Result.error("请先上传根架次测量Excel(Data表)");
                }
                return Result.success(f3FlightService.prepare(t));
            }
            if ("transient_update".equals(t.getKind())) {
                if (t.getTransientUpstreamFile() == null) return Result.error("缺少上游TC27组合稳态模型");
                if (t.getHistoryFile() == null || t.getHistoryFile().isEmpty()) {
                    return Result.error("请先上传瞬态训练历程Excel(20列)");
                }
                return Result.success(tc24Service.startTc27TransientPrepare(t));
            }
            if ("steady_update".equals(t.getKind())) {
                // TC27(F-02):准备=05预览;必需父模型与新增历程
                if (t.getUpstreamModelFile() == null) return Result.error("缺少上游TC24父模型");
                if (t.getHistoryFile() == null || t.getHistoryFile().isEmpty()) {
                    return Result.error("请先上传新增试车历程");
                }
                return Result.success(tc24Service.startTc27Prepare(t));
            }
            return Result.success(tc24Service.runPrepare(t));
        } catch (IOException e) {
            return Result.error("发起数据准备失败: " + e.getMessage());
        }
    }

    @ApiOperation("查看本次下发给程序的配置(适配器config.json)")
    @GetMapping("/projects/{pid}/tasks/{tid}/config")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> taskConfig(@PathVariable("pid") String pid,
                                                  @PathVariable("tid") String tid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            Map<String, Object> cfg = tc24Service.readConfig(pid, tid);
            if (cfg == null) return Result.error("尚未生成配置;请先上传数据并发起辨识或准备");
            return Result.success(cfg);
        } catch (IOException e) {
            return Result.error("读取配置失败: " + e.getMessage());
        }
    }

    @ApiOperation("更新任务配置(飞参建模:求解路径/数据用途/正则化强度)")
    @PostMapping("/projects/{pid}/tasks/{tid}/config")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelingTask> updateTaskConfig(@PathVariable("pid") String pid,
                                                             @PathVariable("tid") String tid,
                                                             @RequestBody Map<String, Object> body) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            Object pr = body.get("parentRoute");
            if (pr != null && !String.valueOf(pr).isEmpty()) t.setParentRoute(String.valueOf(pr));
            Object dm = body.get("dataMethod");
            if (dm != null && !String.valueOf(dm).isEmpty()) t.setDataMethod(String.valueOf(dm));
            Object rs = body.get("regularizationStrength");
            if (rs instanceof Number) t.setRegularizationStrength(((Number) rs).doubleValue());
            Object inc = body.get("includeSmallHistory");
            if (inc != null) {
                boolean nv = Boolean.parseBoolean(String.valueOf(inc));
                // TC27预处理设置变化:旧准备/运行输出归档,下次准备/辨识将全新执行
                // (程序合同:preview要求输出目录不存在;旧prepared数据与新设置身份校验不符会拒绝执行)
                if ("steady_update".equals(t.getKind()) && t.getIncludeSmallHistory() != null
                        && t.getIncludeSmallHistory() != nv) {
                    archiveStaleTc27Output(pid, tid);
                }
                t.setIncludeSmallHistory(nv);
            }
            t.setMessage("配置已更新:路径=" + t.getParentRoute() + " / 数据=" + t.getDataMethod()
                    + " / 小幅段=" + (Boolean.TRUE.equals(t.getIncludeSmallHistory()) ? "使用" : "不使用"));
            return Result.success(store.saveTask(t));
        } catch (IOException e) {
            return Result.error("配置保存失败: " + e.getMessage());
        }
    }

    /** TC27预处理设置变化后归档旧输出目录(tc27 → tc27_stale_<ts>),保留审计,下次全新准备。 */
    private void archiveStaleTc27Output(String pid, String tid) {
        try {
            File workDir = store.taskWorkDir(pid, tid);
            File old = new File(workDir, "tc27");
            if (old.exists()) {
                File backup = new File(workDir, "tc27_stale_" + System.currentTimeMillis());
                if (old.renameTo(backup)) {
                    log.info("TC27输出目录已归档(预处理设置变化): {} -> {}", old.getName(), backup.getName());
                } else {
                    log.warn("TC27输出目录归档失败: {}", old.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            log.warn("TC27输出目录归档异常: task={}", tid, e);
        }
    }

    @ApiOperation("导入模型文件(Excel交付工作簿+可选identity.json,上传并登记为模型成果)")
    @PostMapping("/projects/{pid}/models/import")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelAsset> importModel(@PathVariable("pid") String pid,
                                                       @RequestParam("file") MultipartFile file,
                                                       @RequestParam(value = "identityFile", required = false) MultipartFile identityFile) {
        try {
            EngineModels.EngineProject p = store.getProject(pid);
            String denied = accessDenied(p);
            if (denied != null) return Result.error(denied);
            String safe = file.getOriginalFilename() == null ? "model.xlsx"
                    : new File(file.getOriginalFilename()).getName();
            if (!safe.toLowerCase().endsWith(".xlsx") && !safe.toLowerCase().endsWith(".xls")) {
                return Result.error("仅支持 Excel 模型文件(.xlsx/.xls);交付合同为 Excel 工作簿+identity.json");
            }
            File dir = p.getWorkdir() != null && !p.getWorkdir().isEmpty()
                    ? new File(new File(p.getWorkdir()), "models")
                    : new File(store.projectDir(pid), "models");
            if (!dir.exists() && !dir.mkdirs()) return Result.error("无法创建模型目录");
            File dest = new File(dir, safe);
            file.transferTo(dest);

            EngineModels.ModelAsset m = new EngineModels.ModelAsset();
            m.setProjectId(pid);
            String stem = safe.replaceAll("\\.(xlsx|xls)$", "");
            m.setName(stem);
            m.setSourceBusiness("导入模型");
            m.setStage("导入");
            m.setRoute("—");
            m.setEngineId(p.getEngineId());
            m.setDeliveryWorkbookFile(dest.getAbsolutePath());
            m.setResultStatus("已导入");
            if (identityFile != null && !identityFile.isEmpty()) {
                String iname = new File(identityFile.getOriginalFilename() == null
                        ? "identity.json" : identityFile.getOriginalFilename()).getName();
                File idest = new File(dir, iname);
                identityFile.transferTo(idest);
                m.setIdentityFile(idest.getAbsolutePath());
            }
            // 模型交付工作簿自动登记进项目文件库(model类)
            try {
                FileLibraryEntity entry = new FileLibraryEntity();
                entry.setProjectId(pid);
                entry.setCategory("model");
                entry.setKind("交付工作簿");
                entry.setRefId(m.getId());
                registerLibraryEntry(entry, dest, "交付工作簿");
            } catch (Exception ex) {
                log.warn("导入模型自动入库失败(不影响导入): {}", safe, ex);
            }
            return Result.success(store.saveModel(m));
        } catch (Exception e) {
            log.error("导入模型失败", e);
            return Result.error("导入模型失败: " + e.getMessage());
        }
    }

    @ApiOperation("全局MATLAB日志尾(工作台底部状态栏滚动显示)")
    @GetMapping("/engine-log")
    @RequirePermission(Permission.READ)
    public Result<List<String>> engineLog(@RequestParam(value = "n", defaultValue = "20") int n) {
        return Result.success(com.tsinghua.engine.MatlabLogRing.tail(Math.min(Math.max(n, 1), 300)));
    }

    /* ---------- 新版接入层引擎状态(工作台 footer;共享池聚合 + 专属引擎) ---------- */

    private static final com.fasterxml.jackson.databind.ObjectMapper OM_ENG_STATUS =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final java.util.List<Object[]> engStatusSubs =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.ScheduledExecutorService engStatusPump =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "engine-status-pump");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean engStatusPumpStarted = false;

    @ApiOperation("新版接入层 MATLAB 引擎状态(工作台底部状态栏)")
    @GetMapping("/engine-status")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> engineStatus() {
        return Result.success(aggregateEngineStatus());
    }

    @ApiOperation("引擎状态与日志SSE通知流(工作台;指纹变化才推chg,前端轮询兜底)")
    @GetMapping(value = "/engine-status-stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission(Permission.READ)
    public SseEmitter engineStatusStream() {
        SseEmitter em = new SseEmitter(0L);
        Object[] sub = new Object[]{em, ""};
        engStatusSubs.add(sub);
        em.onCompletion(() -> engStatusSubs.remove(sub));
        em.onTimeout(() -> { engStatusSubs.remove(sub); try { em.complete(); } catch (Exception ignore) { } });
        ensureEngStatusPump();
        return em;
    }

    private synchronized void ensureEngStatusPump() {
        if (!engStatusPumpStarted) {
            engStatusPumpStarted = true;
            engStatusPump.scheduleWithFixedDelay(this::pumpEngineStatus, 3000, 3000,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private void pumpEngineStatus() {
        for (Object[] sub : engStatusSubs) {
            SseEmitter em = (SseEmitter) sub[0];
            try {
                Map<String, Object> status = aggregateEngineStatus();
                List<String> tail = com.tsinghua.engine.MatlabLogRing.tail(20);
                String fp = String.valueOf(String.valueOf(status.get("message")).hashCode())
                        + ':' + (tail.isEmpty() ? "" : tail.get(tail.size() - 1)).hashCode() + ':' + tail.size();
                if (!fp.equals((String) sub[1])) {
                    sub[1] = fp;
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("status", status.get("message"));
                    payload.put("logTail", tail);
                    em.send(SseEmitter.event().name("chg").data(OM_ENG_STATUS.writeValueAsString(payload)));
                }
            } catch (IOException io) {
                engStatusSubs.remove(sub);
                try { em.complete(); } catch (Exception ignore) { }
            } catch (Exception e) {
                log.debug("引擎状态SSE泵异常(下周期重试): {}", e.getMessage());
            }
        }
    }

    /**
     * 聚合新版工作台实际使用的引擎:
     * 共享池 = 个性化建模(TC24)池 + 试车台一次性任务池 + 飞参/自演化复用的 program 池;
     * 专属引擎 = AFO 预热/会话 + 全模式会话(不走共享池,只计入"专属")。
     */
    private Map<String, Object> aggregateEngineStatus() {
        Map<String, Object> data = new LinkedHashMap<>();
        // 引擎唯一开关(engine.mode=cpp|matlab):前端左下角据此显示实际后端,不再写死 MATLAB R2019b
        data.put("mode", dmgCppProperties == null ? "cpp" : dmgCppProperties.getEngineMode());
        // C++ 原生引擎(dmg-server)优先:零 MATLAB 目标机的实际执行后端
        if (dmgCppProperties != null && dmgCppProperties.isEnabled()
                && dmgCppServer != null && dmgCppServer.isAvailable()) {
            data.put("status", "ready");
            data.put("message", "[C++] 原生引擎(dmg-server)已就绪");
            data.put("backend", "dmg-cpp");
            return data;
        }
        if (dmgCppProperties != null && dmgCppProperties.isEnabled()
                && dmgCppServer != null && !dmgCppServer.isAvailable()) {
            data.put("status", "failed");
            data.put("message", "[C++] dmg-server 未就绪(engine.mode=cpp);仿真不可用,请检查 dmg-server 进程");
            data.put("backend", "dmg-cpp");
            return data;
        }
        if (!programService.isMatlabEngineEnabled()) {
            data.put("status", "disabled");
            data.put("message", "[C++] engine.mode=cpp；MATLAB 引擎池未预热（仅 engine.mode=matlab 时预热）");
            return data;
        }
        List<com.tsinghua.matlab.MatlabEnginePool> pools = new ArrayList<>();
        addPool(pools, programService.enginePool());
        addPool(pools, tc24Service.enginePoolRef());
        addPool(pools, testbenchService.enginePoolRef());

        int idle = 0, total = 0, max = 0, waiting = 0;
        boolean ready = false, starting = false, failed = !pools.isEmpty();
        for (com.tsinghua.matlab.MatlabEnginePool p : pools) {
            idle += p.idleCount();
            total += p.totalCount();
            max += p.maxEngines();
            waiting += p.waitingCount();
            ready |= p.isReady();
            starting |= p.isStarting();
            failed &= p.isFailed();
        }
        int dedicated = afoService.dedicatedEngineCount() + testbenchService.sessionEngineCount();

        if (ready) {
            String msg = "[MATLAB] 引擎已就绪（空闲 " + idle + " / 已建 " + total
                    + " · 上限 " + max + " · 排队 " + waiting;
            if (dedicated > 0) msg += " · 专属 " + dedicated;
            msg += "）";
            data.put("status", "ready");
            data.put("message", msg);
            data.put("idle", idle);
            data.put("total", total);
            data.put("max", max);
            data.put("waiting", waiting);
            data.put("dedicated", dedicated);
        } else if (starting) {
            data.put("status", "starting");
            data.put("message", "[MATLAB] 引擎启动中...（已建 " + total + " / 上限 " + max + "）");
        } else if (failed) {
            data.put("status", "failed");
            data.put("message", "[MATLAB] 引擎启动失败，仿真无法运行");
        } else {
            data.put("status", "starting");
            data.put("message", "[MATLAB] 引擎启动中...");
        }
        return data;
    }

    private static void addPool(List<com.tsinghua.matlab.MatlabEnginePool> pools,
                                com.tsinghua.matlab.MatlabEnginePool p) {
        if (p != null) pools.add(p);
    }

    @ApiOperation("请求停止辨识")
    @PostMapping("/projects/{pid}/tasks/{tid}/stop")
    @RequirePermission(Permission.CREATE)
    public Result<Boolean> stopTask(@PathVariable("pid") String pid,
                                    @PathVariable("tid") String tid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
        } catch (IOException e) {
            return Result.error("读取项目失败: " + e.getMessage());
        }
        boolean ok = tc24Service.requestStop(pid, tid);
        return ok ? Result.success(true) : Result.error("当前没有可停止的辨识执行");
    }

    @ApiOperation("发起可选UQ评估(F-07-TC24: Start_TC24_07,method=B|C|D,particleCount=512|1024)")
    @PostMapping("/projects/{pid}/tasks/{tid}/uq")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.UqRecord> runUq(@PathVariable("pid") String pid,
                                               @PathVariable("tid") String tid,
                                               @RequestParam(value = "method", defaultValue = "B") String method,
                                               @RequestBody(required = false) Map<String, Object> body) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            // 自演化UQ走F3合同(uqpreview→uqconfirm→uqrun),方法限C/D;
            // TC24 UQ(要求point_id稳态均值观测表)不适用于自演化
            if ("evolution".equals(t.getKind())) {
                String em = method == null ? "D" : method.trim().toUpperCase();
                if (!em.matches("[CD]")) return Result.error("自演化UQ方法仅支持C/D");
                f3FlightService.runEvolutionUq(t, em); // 异步执行;状态经task.uqStatus轮询,响应无UqRecord载荷
                return Result.success((EngineModels.UqRecord) null);
            }
            // F-07-F3:稳态飞参建模有自己的MATLAB UQ通道(Start_FlightModelAdapt_15),数据放在
            // identificationFile/validationFile,交付是 delivery/model.xlsx;TC24 UQ要求2p4参数化
            // 交付+point_id稳态均值表,不能混用。此前这里落到通用校验读trainingFile(null),在发起
            // UQ之前就报「缺少训练数据」,uqStatus/logTail全为空——按kind分流到F3专用链。
            if ("flight_steady".equals(t.getKind())) {
                String em = method == null ? "D" : method.trim().toUpperCase();
                if (!em.matches("[CD]")) return Result.error("稳态飞参UQ方法仅支持C/D(F-07-F3合同)");
                f3FlightService.runFlightSteadyUq(t, em);
                return Result.success((EngineModels.UqRecord) null);
            }
            // 过渡态飞参:交付程序 sht_f3_transient_task 无UQ动作(capabilities仅
            // check/preview/confirm/estimate/run/resume/validate),且状态表明确标注
            // uqStatus=not_evaluated_for_transient_combination。给出真实原因,不再误报缺训练数据。
            if ("flight_transient".equals(t.getKind())) {
                return Result.error("过渡态飞参建模暂不支持不确定性评估:当前交付程序未实现过渡态组合的UQ动作,"
                        + "稳态飞参的C/D合同不适用于过渡态;如需区间评估请改走稳态飞参建模");
            }
            if (!EngineModels.ModelingTask.ST_COMPLETED.equals(t.getStatus())) {
                return Result.error("请先完成确定性辨识,再发起不确定性评估");
            }
            // TC27更新任务不消费本任务trainingFile:其UQ输入由模型成果身份JSON、上游2p4交付、
            // 稳态均值与训练历程共同组成(runTc27Uq内部逐项校验并给出精确错误)。原先把所有非evolution
            // kind一律查trainingFile,导致transient_update的TC27分流永远不可达。
            boolean tc27Task = "steady_update".equals(t.getKind()) || "transient_update".equals(t.getKind());
            if (!tc27Task && (t.getTrainingFile() == null || t.getTrainingFile().isEmpty())) {
                return Result.error("缺少训练数据");
            }
            if (t.getUqStatus() != null && ("EXECUTING".equals(t.getUqStatus()) || "PREPARING".equals(t.getUqStatus()))) {
                return Result.error("UQ评估正在执行中,不能重复发起");
            }
            // 待评估模型:优先按 modelAssetId 取已登记模型成果;未指定时取本任务最新登记
            String modelAssetId = body == null ? null : (String) body.get("modelAssetId");
            EngineModels.ModelAsset asset = null;
            List<EngineModels.ModelAsset> models = store.listModels(pid);
            for (EngineModels.ModelAsset m : models) {
                if (modelAssetId != null && modelAssetId.equals(m.getId())) { asset = m; break; }
                if (modelAssetId == null && tid.equals(m.getTaskId())) { asset = m; break; }
            }
            if (asset == null || asset.getDeliveryWorkbookFile() == null) {
                return Result.error("未找到已登记的模型成果;请先在建模结果页登记到模型成果");
            }
            // 资产必须属于本任务:曾出现把自演化模型资产选给TC24任务评估(交付为evolution_index表,
            // 无Manifest),B提案的D快评在sht_load_2p4_deterministic_delivery读Manifest即失败
            if (!tid.equals(asset.getTaskId())) {
                return Result.error("所选模型成果属于其他任务(" + asset.getName() + ");"
                        + "请选择本任务(" + t.getName() + ")登记的模型成果再发起评估");
            }
            String m = method == null ? "B" : method.trim().toUpperCase();
            if (!m.matches("[BCD]")) return Result.error("评估方法仅支持 B/C/D");
            Integer particleCount = null;
            if (body != null && body.get("particleCount") != null) {
                particleCount = Integer.parseInt(String.valueOf(body.get("particleCount")));
                if (particleCount != 512 && particleCount != 1024) {
                    return Result.error("粒子数仅支持 512 或 1024(程序合同 sht_tc24_b_config)");
                }
            }
            // F-07-TC27: 更新后试车模型(试车稳态更新/过渡态试车建模)的不确定性评估走TC27专用合同;
            // TC24路径(F-07-TC24)要求2p4参数化交付,TC27交付(如tc27_deterministic_*)会被Manifest列校验拒绝
            if ("transient_update".equals(t.getKind())) {
                // 全量核查发现:该kind建模输入只有组合稳态模型(transientUpstreamFile)+瞬态训练历程,
                // 而TC27 UQ输入合同(sht_tc27_uq_input_contract)强制要求上游2p4参数化交付、
                // 稳态均值Excel、试车历程三份文件并据此重算05准备数据。两者契约不同,后端
                // runTc27Uq会依次报「缺少上游2p4参数化交付/稳态训练均值Excel」。与其让用户在
                // 第1个错误上反复试,不如直接说明能力边界(交付程序没有过渡态UQ入口)。
                return Result.error("过渡态试车建模(transient_update)的UQ在当前交付程序下未接通:该kind只登记了组合稳态模型与瞬态训练历程,"
                        + "而F-07-TC27的UQ合同要求上游2p4参数化交付、稳态均值Excel、试车历程三份文件并重算05准备数据;"
                        + "如需区间评估请使用「试车稳态更新」任务的UQ页");
            }
            if ("steady_update".equals(t.getKind())) {
                String em = method == null ? "D" : method.trim().toUpperCase();
                if (!em.matches("[CD]")) return Result.error("更新后试车模型UQ方法仅支持C/D(F-07-TC27合同)");
                return Result.success(tc24Service.runTc27Uq(t, em, asset.getDeliveryWorkbookFile(), asset.getId()));
            }
            String dwName = new File(asset.getDeliveryWorkbookFile()).getName().toLowerCase();
            if (dwName.startsWith("tc27_deterministic_")) {
                return Result.error("所选模型成果是TC27更新交付;其不确定性评估请在本任务(试车稳态更新/过渡态试车建模)的评估页发起");
            }
            return Result.success(tc24Service.runUq(t, m, asset.getDeliveryWorkbookFile(),
                    particleCount, asset.getId()));
        } catch (Exception e) {
            log.error("发起UQ评估失败", e);
            return Result.error("发起UQ评估失败: " + e.getMessage());
        }
    }

    @ApiOperation("UQ区间结果表(04-15:解析区间交付Excel,返回表头与前100行+追溯字段;sheet可切换页签;recordId指定历史评估记录)")
    @GetMapping("/projects/{pid}/tasks/{tid}/uq/interval-table")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> uqIntervalTable(@PathVariable("pid") String pid,
                                                       @PathVariable("tid") String tid,
                                                       @org.springframework.web.bind.annotation.RequestParam(value = "sheet", required = false) String sheet,
                                                       @org.springframework.web.bind.annotation.RequestParam(value = "recordId", required = false) String recordId) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            File wb;
            EngineModels.UqRecord rec = null;
            Map<String, Object> uqRes = null;
            if (recordId != null && !recordId.trim().isEmpty()) {
                rec = store.getUqRecord(pid, recordId.trim());
                if (rec == null) return Result.error("评估记录不存在");
            } else {
                // 未指定记录:默认定位该任务最新一条已完成评估(进来即显示最新结果)
                for (EngineModels.UqRecord r : store.listUqRecords(pid)) {
                    if (tid.equals(r.getTaskId())
                            && EngineModels.UqRecord.ST_COMPLETED.equals(r.getStatus())) { rec = r; break; }
                }
                uqRes = t.getUqResult();
            }
            // 04-15 结果优先取评估明细 delivery.parameterTable:
            // 方法B/transient_instant 等交付Excel未必含后验统计列,直接读表会得到"尚无UQ区间交付"
            if (rec != null) {
                Map<String, Object> fromDetail = buildUqIntervalFromDetail(pid, rec, sheet);
                if (fromDetail != null) return Result.success(fromDetail);
            }
            if (rec != null) {
                if (rec.getDeliveryFile() != null && new File(rec.getDeliveryFile()).isFile()) {
                    wb = new File(rec.getDeliveryFile());
                } else {
                    wb = tc24Service.findUqDeliveryForRecord(pid, rec);
                }
                if (wb == null || !wb.isFile()) return Result.error("该评估记录的区间交付Excel不存在或已移动");
            } else {
                if (uqRes == null || uqRes.get("workbook") == null) {
                    return Result.error("尚无UQ区间交付(评估完成后再查看)");
                }
                wb = new File(String.valueOf(uqRes.get("workbook")));
                if (!wb.isFile()) return Result.error("区间交付文件不存在: " + wb.getName());
            }
            Map<String, Object> out = previewFileMap(wb, wb.getName(), "xlsx", wb.length(), null, sheet);
            // 追溯字段随表下发,前端按04-15口径展示来源
            if (rec != null) {
                out.put("recordMode", true);
                out.put("method", rec.getMethod());
                out.put("runTag", rec.getRunId());
                if (rec.getMessage() != null) out.put("intervalStatus", rec.getMessage());
                out.put("uqStartedAt", rec.getStartedAt());
                out.put("uqFinishedAt", rec.getFinishedAt());
            } else {
                for (String k : new String[]{"method", "runTag", "intervalStatus", "sourceWorkbook", "outputRoot", "reportRoot"}) {
                    if (uqRes.get(k) != null) out.put(k, uqRes.get(k));
                }
                out.put("uqStartedAt", t.getUqStartedAt());
                out.put("uqFinishedAt", t.getUqFinishedAt());
            }
            return Result.success(out);
        } catch (Exception e) {
            log.error("UQ区间表解析失败", e);
            return Result.error("区间表解析失败: " + e.getMessage());
        }
    }

    /** 从UQ明细 delivery.parameterTable 构造04-15区间表(表头/行/sheet页签)。
     *  明细文件缺失时按与 uqDetail 相同的回读逻辑即时补生成;不可用时返回null由调用方回退Excel。 */
    private Map<String, Object> buildUqIntervalFromDetail(String pid, EngineModels.UqRecord rec, String sheet) {
        try {
            File detail = new File(rec.getDetailFile() == null ? "" : rec.getDetailFile());
            if (!detail.isFile()) {
                File excel = tc24Service.findUqDeliveryForRecord(pid, rec);
                if (excel == null) return null;
                StringBuilder err = new StringBuilder();
                detail = tc24Service.readExcelDetailVerbose(pid, excel,
                        new File(excel.getParentFile(), rec.getRunId() + "_dmg_uq_detail.json"), err);
                if (detail == null) { log.warn("04-15区间表明细回读失败: {}", err); return null; }
                rec.setDetailFile(detail.getAbsolutePath());
                store.saveUqRecord(rec);
            }
            Object root = new com.fasterxml.jackson.databind.ObjectMapper().readValue(detail, Object.class);
            if (!(root instanceof Map)) return null;
            Map<?, ?> rm = (Map<?, ?>) root;
            Object dv = rm.get("delivery");
            Object ptObj = (dv instanceof Map) ? ((Map<?, ?>) dv).get("parameterTable") : rm.get("parameterTable");
            if (!(ptObj instanceof List) || ((List<?>) ptObj).isEmpty()) return null;
            String sh = (sheet == null || sheet.trim().isEmpty()) ? "全部参数" : sheet.trim();
            List<String> headers = new ArrayList<>();
            headers.add("参数节点"); headers.add("节点坐标"); headers.add("确定性值");
            headers.add("评估均值"); headers.add("95%下限"); headers.add("95%上限"); headers.add("本次处理");
            List<List<Object>> rows = new ArrayList<>();
            for (Object o : (List<?>) ptObj) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> p = (Map<?, ?>) o;
                String kind = String.valueOf(p.get("groupKind") == null ? "" : p.get("groupKind"));
                if ("燃油偏置".equals(sh)) {
                    if (!"fuel_bias".equals(kind)) continue;
                } else if ("工程补偿与诊断".equals(sh)) {
                    if (!"constant".equals(kind) && !"health_constant".equals(kind)) continue;
                } else if (!"全部参数".equals(sh)) {
                    // 交付Excel原生页签(如 ParameterSummary)暂无明细映射时不臆造,回退Excel
                    return null;
                }
                List<Object> row = new ArrayList<>();
                row.add(uqCell(p.get("name")));
                row.add(uqCell(p.get("coordinate")));
                row.add(uqCell(p.get("deterministicEstimate")));
                row.add(uqCell(p.get("posteriorMean")));
                row.add(uqCell(p.get("posteriorQ025")));
                row.add(uqCell(p.get("posteriorQ975")));
                row.add(p.get("deterministicEstimate") == null ? "条件分布传播(未独立抽样)" : "本次抽样");
                rows.add(row);
            }
            // 04-15三个页签是稳定的分类视图:某分类本条评估恰好无参数(如方法D无fuel_bias条件样本)
            // 也必须返回空表+完整sheetNames,不能 return null 回退Excel——否则Excel没有同名sheet,
            // previewFileMap 会甩出真实sheet名,前端页签栏被替换,表现为"三个tab切换后消失"。
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sheetNames", java.util.Arrays.asList("全部参数", "燃油偏置", "工程补偿与诊断"));
            out.put("sheet", sh);
            out.put("headers", headers);
            out.put("rows", rows);
            out.put("totalRows", rows.size());
            out.put("recordMode", true);
            out.put("source", "detail.parameterTable");
            if (rows.isEmpty()) {
                out.put("emptyHint", "本次评估的明细中无「" + sh + "」分类的参数区间;该分类仍保留页签,可切换其他分类查看。");
            }
            out.put("method", rec.getMethod());
            out.put("runTag", rec.getRunId());
            if (rec.getMessage() != null) out.put("intervalStatus", rec.getMessage());
            out.put("uqStartedAt", rec.getStartedAt());
            out.put("uqFinishedAt", rec.getFinishedAt());
            return out;
        } catch (Exception e) {
            log.warn("从明细构造04-15区间表失败(回退Excel): {}", e.toString());
            return null;
        }
    }

    private static String uqCell(Object v) { return v == null ? "" : String.valueOf(v); }

    @ApiOperation("下载UQ区间交付Excel(导出参数表)")
    @GetMapping("/projects/{pid}/tasks/{tid}/uq/workbook")
    @RequirePermission(Permission.READ)
    public org.springframework.http.ResponseEntity<?> uqWorkbook(@PathVariable("pid") String pid,
                                                                 @PathVariable("tid") String tid) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return org.springframework.http.ResponseEntity.badRequest().body(Result.error("任务不存在"));
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return org.springframework.http.ResponseEntity.status(403).body(Result.error(denied));
            Map<String, Object> uqRes = t.getUqResult();
            if (uqRes == null || uqRes.get("workbook") == null) {
                return org.springframework.http.ResponseEntity.status(404).body(Result.error("尚无UQ区间交付"));
            }
            File wb = new File(String.valueOf(uqRes.get("workbook")));
            if (!wb.isFile()) return org.springframework.http.ResponseEntity.status(404)
                    .body(Result.error("区间交付文件不存在: " + wb.getName()));
            String cd = "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(wb.getName(), "UTF-8");
            return org.springframework.http.ResponseEntity.ok()
                    .header("Content-Disposition", cd)
                    .header("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                    .body(new org.springframework.core.io.FileSystemResource(wb));
        } catch (Exception e) {
            return org.springframework.http.ResponseEntity.status(500).body(Result.error("下载失败: " + e.getMessage()));
        }
    }

    @ApiOperation("取消UQ评估(协作取消,结果作废)")
    @PostMapping("/projects/{pid}/tasks/{tid}/uq/stop")
    @RequirePermission(Permission.CREATE)
    public Result<Boolean> cancelUq(@PathVariable("pid") String pid,
                                    @PathVariable("tid") String tid) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            // 自演化/稳态飞参UQ日志与取消走F3执行通道,与TC24互不相干
            if ("evolution".equals(t.getKind())) {
                boolean ok = f3FlightService.stopEvolutionUq(t);
                return ok ? Result.success(true) : Result.error("当前没有可取消的评估");
            }
            if ("flight_steady".equals(t.getKind())) {
                boolean ok = f3FlightService.stopFlightUq(t);
                return ok ? Result.success(true) : Result.error("当前没有可取消的评估");
            }
            boolean ok = tc24Service.requestUqCancel(pid, tid);
            return ok ? Result.success(true) : Result.error("当前没有可取消的评估");
        } catch (IOException e) {
            return Result.error("取消UQ评估失败: " + e.getMessage());
        }
    }

    @ApiOperation("UQ评估记录列表(一份模型可多份评估)")
    @GetMapping("/projects/{pid}/uq-records")
    @RequirePermission(Permission.READ)
    public Result<List<EngineModels.UqRecord>> listUqRecords(@PathVariable("pid") String pid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            return Result.success(store.listUqRecords(pid));
        } catch (IOException e) {
            return Result.error("读取UQ记录失败: " + e.getMessage());
        }
    }

    @ApiOperation("UQ评估结果明细(参数区间表,task='read' 回读交付Excel)")
    @GetMapping("/projects/{pid}/uq-records/{uid}/detail")
    @RequirePermission(Permission.READ)
    public Result<Object> uqDetail(@PathVariable("pid") String pid,
                                   @PathVariable("uid") String uid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.UqRecord r = store.getUqRecord(pid, uid);
            if (r == null) return Result.error("UQ记录不存在");
            if (!EngineModels.UqRecord.ST_COMPLETED.equals(r.getStatus())) {
                return Result.error("结果明细尚未生成或评估未完成");
            }
            // 明细JSON缺失时即时补生成(历史记录同样生效);交付Excel定位含delivery.workbookFile回补
            File detail = new File(r.getDetailFile() == null ? "" : r.getDetailFile());
            if (!detail.isFile()) {
                File excel = tc24Service.findUqDeliveryForRecord(pid, r);
                if (excel == null) return Result.error("未找到UQ交付Excel,无法生成结果明细");
                // 根因透出:回读失败的MATLAB断言/异常消息直接进响应,不再只给笼统提示
                StringBuilder err = new StringBuilder();
                detail = tc24Service.readExcelDetailVerbose(pid, excel,
                        new File(excel.getParentFile(), r.getRunId() + "_dmg_uq_detail.json"), err);
                if (detail == null) {
                    String cause = err.length() > 0 ? err.toString() : "回读程序未通过";
                    return Result.error("结果明细生成失败: " + cause
                            + ";详细堆栈见服务端日志(结果明细回读失败)");
                }
                r.setDetailFile(detail.getAbsolutePath());
                store.saveUqRecord(r);
            }
            return Result.success(new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(detail, Object.class));
        } catch (IOException e) {
            return Result.error("读取UQ明细失败: " + e.getMessage());
        }
    }

    @ApiOperation("辨识结果明细(曲线/节点表/逐通道误差,task='read' 回读 result_view.mat)")
    @GetMapping("/projects/{pid}/tasks/{tid}/result-detail")
    @RequirePermission(Permission.READ)
    public Result<Object> resultDetail(@PathVariable("pid") String pid,
                                       @PathVariable("tid") String tid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            if (t.getResultDetailFile() == null || !new File(t.getResultDetailFile()).exists()) {
                // 存量 C++ 任务在修复前没有登记明细文件:按结果目录现查一次并回填,免重跑
                File found = findCppResultDetail(t);
                if (found == null) return Result.error("结果明细尚未生成;辨识完成后自动生成");
                t.setResultDetailFile(found.getAbsolutePath());
                store.saveTask(t);
            }
            Object detail = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(new File(t.getResultDetailFile()), Object.class);
            if (detail instanceof Map) {
                normalizeCppPredictionTables((Map<String, Object>) detail);
            }
            return Result.success(detail);
        } catch (IOException e) {
            return Result.error("读取结果明细失败: " + e.getMessage());
        }
    }

    /** C++ 结构化辨识明细的预测表是宽表(每行一工况,列 Np_meas/Np_pred/Np_err...),
     *  而前端「输出与误差」01-10 逐工况对照期待长表(field/measured/baseline_model/corrected_model)。
     *  在 /result-detail 返回前做一次只读归一化:宽表→长表,起点逐点值 C++ 未产出时留空不伪造。 */
    @SuppressWarnings("unchecked")
    private void normalizeCppPredictionTables(Map<String, Object> detail) {
        for (String key : new String[]{"predictionTrainingTable", "predictionTestTable"}) {
            Object v = detail.get(key);
            if (!(v instanceof List) || ((List<?>) v).isEmpty()) continue;
            List<?> rows = (List<?>) v;
            if (!(rows.get(0) instanceof Map)) continue;
            Map<String, Object> r0 = (Map<String, Object>) rows.get(0);
            if (r0.containsKey("field") || r0.containsKey("measured")) continue; // 已是 MATLAB 长表
            List<String> fields = new ArrayList<>();
            for (String k : r0.keySet()) {
                if (k.endsWith("_meas")) fields.add(k.substring(0, k.length() - "_meas".length()));
            }
            if (fields.isEmpty()) continue;
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : rows) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> r = (Map<String, Object>) o;
                Object pid = r.get("point_id");
                for (String f : fields) {
                    Map<String, Object> nr = new LinkedHashMap<>();
                    nr.put("field", f);
                    if (pid != null) nr.put("point_id", pid);
                    Object meas = r.get(f + "_meas"), pred = r.get(f + "_pred"), err = r.get(f + "_err");
                    nr.put("measured", meas);
                    nr.put("corrected_model", pred);
                    nr.put("baseline_model", r.get(f + "_base"));
                    double m = numOf(meas), p = numOf(pred), e = numOf(err);
                    if (!Double.isNaN(m) && Math.abs(m) > 1e-12) {
                        double diff = !Double.isNaN(p) ? p - m : e;
                        if (!Double.isNaN(diff)) nr.put("corrected_relative_error_pct", diff / Math.abs(m) * 100.0);
                    }
                    out.add(nr);
                }
            }
            if (!out.isEmpty()) detail.put(key, out);
        }
    }

    private double numOf(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v == null) return Double.NaN;
        try { return Double.parseDouble(String.valueOf(v).trim()); }
        catch (Exception e) { return Double.NaN; }
    }

    /** C++ 引擎写出的结构化明细回查:{outputDirectory}/{runId}/dmg_result_detail.json。 */
    private File findCppResultDetail(EngineModels.ModelingTask t) {
        if (!(t.getResult() instanceof Map)) return null;
        Map<?, ?> r = (Map<?, ?>) t.getResult();
        Object od = r.get("outputDirectory");
        if (od == null || String.valueOf(od).trim().isEmpty()) return null;
        File dir = new File(String.valueOf(od).trim());
        Object rid = r.get("runId");
        if (rid != null && !String.valueOf(rid).trim().isEmpty()) {
            File f = new File(new File(dir, String.valueOf(rid).trim()), "dmg_result_detail.json");
            if (f.isFile()) return f;
        }
        File flat = new File(dir, "dmg_result_detail.json");
        return flat.isFile() ? flat : null;
    }

    @ApiOperation("F3/自演化运行结果清单(f3_result_manifest.json:收敛/估时/参数量;04组与06组估时与运行包视图数据源)")
    @GetMapping("/projects/{pid}/tasks/{tid}/f3-manifest")
    @RequirePermission(Permission.READ)
    public Result<Object> f3Manifest(@PathVariable("pid") String pid,
                                     @PathVariable("tid") String tid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            Object res = t.getResult();
            String mj = null;
            if (res instanceof Map) {
                Object o = ((Map<?, ?>) res).get("manifestJson");
                if (o != null) mj = String.valueOf(o);
            }
            if (mj == null || mj.isEmpty()) return Result.error("结果清单尚未生成;执行完成后自动生成");
            File f = new File(mj);
            if (!f.isFile()) return Result.error("结果清单文件不存在: " + f.getName());
            return Result.success(new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(f, Object.class));
        } catch (IOException e) {
            return Result.error("读取结果清单失败: " + e.getMessage());
        }
    }

    @ApiOperation("F3/自演化运行资产三件套:manifest(估时收敛)+confirm(运行包绑定SHA/参数状态)+summary(执行摘要md,含分段与四通道RMSE表;不改MATLAB源码即可渲染04-09/10、06-x)")
    @GetMapping("/projects/{pid}/tasks/{tid}/f3-artifacts")
    @RequirePermission(Permission.READ)
    public Result<Object> f3Artifacts(@PathVariable("pid") String pid,
                                      @PathVariable("tid") String tid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String sub;
            if ("flight_steady".equals(t.getKind())) sub = "f3-steady";
            else if ("flight_transient".equals(t.getKind())) sub = "f3-transient";
            else if ("evolution".equals(t.getKind())) sub = "evolution";
            else return Result.error("该任务类型无F3运行资产: " + t.getKind());
            File workDir = store.taskWorkDir(pid, tid);
            Map<String, Object> out = new LinkedHashMap<>();
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            // 1) 结果清单(f3_result_manifest.json):优先任务result里的路径,兜底目录探测
            String mj = null;
            if (t.getResult() instanceof Map) {
                Object o = ((Map<?, ?>) t.getResult()).get("manifestJson");
                if (o != null) mj = String.valueOf(o);
            }
            if (mj == null || mj.isEmpty() || !new File(mj).isFile()) {
                File cand = findNewest(new File(workDir, sub), 4, (d, n) -> n.toLowerCase().endsWith("manifest.json"));
                mj = cand != null ? cand.getAbsolutePath() : null;
            }
            if (mj != null && new File(mj).isFile()) {
                out.put("manifest", om.readValue(new File(mj), Object.class));
            }
            // 2) 确认结果(f3-confirm-result.json):父绑定SHA/运行包关联/参数状态
            File confirm = findNewest(new File(workDir, sub + "-work"), 2,
                    (d, n) -> n.toLowerCase().endsWith("f3-confirm-result.json"));
            if (confirm != null && confirm.isFile()) {
                out.put("confirm", om.readValue(confirm, Object.class));
            }
            // 3) 执行摘要(md):分段表/四通道观测误差表/部件工作范围
            File reportRoot = new File(workDir, sub + "-report");
            File summary = findNewest(reportRoot, 6,
                    (d, n) -> n.toLowerCase().endsWith(".md") && n.toLowerCase().contains("summary"));
            if (summary != null && summary.isFile()) {
                byte[] raw = java.nio.file.Files.readAllBytes(summary.toPath());
                // 交付程序文本产物按fopen显式UTF-8写出的,严格UTF-8优先,失败回退GBK
                // (GBK SESSION只适用于.m源码与引擎控制台输出,此前按GBK解UTF-8 md导致界面乱码)
                out.put("summaryMd", decodeProgramText(raw));
                out.put("summaryFile", summary.getAbsolutePath());
            }
            out.put("confirmIdentity", t.getResult() instanceof Map
                    && ((Map<?, ?>) t.getResult()).get("deliveryWorkbookFile") != null
                    ? String.valueOf(((Map<?, ?>) t.getResult()).get("deliveryWorkbookFile")) : null);
            if (out.isEmpty()) return Result.error("F3运行资产尚未生成;输入核验后自动写入");
            return Result.success(out);
        } catch (IOException e) {
            return Result.error("读取F3运行资产失败: " + e.getMessage());
        }
    }

    /** 交付程序文本产物解码:厂商md/JSON按fopen显式UTF-8写出,严格UTF-8优先,
     *  解码失败回退GBK(引擎会话GBK只适用于.m源码与控制台输出,不适用于文本产物)。 */
    private static String decodeProgramText(byte[] raw) {
        try {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(raw)).toString();
        } catch (Exception e) {
            return new String(raw, com.tsinghua.matlab.MatlabCharset.SESSION);
        }
    }

    /** 递归找最新匹配文件(限深,按修改时间取最新;找不到返回null)。 */
    private File findNewest(File root, int maxDepth, java.util.function.BiPredicate<File, String> nameTest) {
        if (root == null || !root.isDirectory()) return null;
        try (java.util.stream.Stream<Path> walk = Files.walk(root.toPath(), maxDepth)) {
            return walk.map(Path::toFile)
                    .filter(f -> f.isFile() && nameTest.test(f.getParentFile(), f.getName()))
                    .max(Comparator.comparingLong(File::lastModified)).orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    @ApiOperation("时序预览与选段清单(04-04/04-21窗口时间轴、03-02/03片段、05-03/04事件):输入Excel时序降采样+预处理确认产物segments/events/windows清单;不改MATLAB源码,全部读已落盘文件")
    @GetMapping("/projects/{pid}/tasks/{tid}/timeline-preview")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> timelinePreview(@PathVariable("pid") String pid,
                                                       @PathVariable("tid") String tid,
                                                       @org.springframework.web.bind.annotation.RequestParam(value = "file", required = false, defaultValue = "identification") String file) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            Map<String, Object> out = new LinkedHashMap<>();
            // 1) 输入Excel定位:flight系列用 identificationFile/validationFile;transient_update用 trainingFile/historyFile
            String src;
            boolean validation = "validation".equalsIgnoreCase(file);
            if ("transient_update".equals(t.getKind())) {
                src = validation ? t.getHistoryFile() : t.getTrainingFile();
            } else {
                src = validation ? t.getValidationFile() : t.getIdentificationFile();
            }
            out.put("sourceKind", validation ? "validation" : "identification");
            out.put("sourceFile", src);
            if (src == null || src.isEmpty() || !new File(src).isFile()) {
                out.put("series", new ArrayList<>());
                out.put("segments", new ArrayList<>());
                out.put("events", new ArrayList<>());
                out.put("windows", new ArrayList<>());
                out.put("message", "输入文件尚未登记或不存在");
                return Result.success(out);
            }
            // 2) 时序降采样(所有数值列,每列最多1200点)
            out.putAll(timelineSeries(new File(src)));
            // 3) 预处理确认产物(flight系列:f3-confirm-result.json → trainingWorkbook/validationWorkbook → segments/events/windows)
            String sub;
            if ("flight_steady".equals(t.getKind())) sub = "f3-steady";
            else if ("flight_transient".equals(t.getKind())) sub = "f3-transient";
            else if ("evolution".equals(t.getKind())) sub = "evolution";
            else sub = null;
            List<Map<String, Object>> segs = new ArrayList<>();
            List<Map<String, Object>> evs = new ArrayList<>();
            List<Map<String, Object>> wins = new ArrayList<>();
            List<String> selectionIds = new ArrayList<>();
            if (sub != null) {
                File workDir = store.taskWorkDir(pid, tid);
                File confirm = findNewest(new File(workDir, sub + "-work"), 2,
                        (d, n) -> n.toLowerCase().endsWith("f3-confirm-result.json"));
                if (confirm != null && confirm.isFile()) {
                    Map<String, Object> cf = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(confirm, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
                    Object sel = cf.get("selection");
                    if (sel instanceof Map) {
                        Object ids = ((Map<?, ?>) sel).get(validation ? "independent_validation" : "identification");
                        if (ids instanceof List) for (Object o : (List<?>) ids) selectionIds.add(String.valueOf(o));
                    }
                    // 预处理Excel:确认结果里登记的 trainingWorkbook/validationWorkbook
                    String wbKey = validation ? "validationWorkbook" : "trainingWorkbook";
                    String wbPath = cf.get(wbKey) != null ? String.valueOf(cf.get(wbKey)) : null;
                    if (wbPath != null && new File(wbPath).isFile()) {
                        segs = readSheetMaps(new File(wbPath), "segments", 400);
                        evs = readSheetMaps(new File(wbPath), "transient_events", 100);
                        wins = readSheetMaps(new File(wbPath), "transient_windows", 100);
                        out.put("segmentsFile", wbPath);
                    }
                }
            }
            out.put("segments", segs);
            out.put("events", evs);
            out.put("windows", wins);
            out.put("selectionIds", selectionIds);
            return Result.success(out);
        } catch (Exception e) {
            log.error("时序预览失败", e);
            return Result.error("时序预览失败: " + e.getMessage());
        }
    }

    /** 输入Excel Data表时序:数值列全量降采样(每列<=1200点),返回 series[{name,t[],y[]}] 与 rowCount。 */
    private Map<String, Object> timelineSeries(File xlsx) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> series = new ArrayList<>();
        int total = 0;
        try (InputStream in = Files.newInputStream(xlsx.toPath()); Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheet("Data");
            if (sheet == null) {
                for (int i = 0; i < wb.getNumberOfSheets(); i++) {
                    String n = wb.getSheetName(i);
                    if ("Data".equalsIgnoreCase(n) || "数据".equals(n)) { sheet = wb.getSheetAt(i); break; }
                }
            }
            if (sheet == null) sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            Row hr = sheet.getRow(0);
            int cols = hr == null ? 0 : (int) Math.min(hr.getLastCellNum(), 24);
            List<String> headers = new ArrayList<>();
            for (int c = 0; c < cols; c++) headers.add(fmt.formatCellValue(hr.getCell(c)).trim());
            int timeCol = -1;
            for (int c = 0; c < cols; c++) {
                if (headers.get(c).toLowerCase().matches("(time_s|time|t_s|时间).*")) { timeCol = c; break; }
            }
            if (timeCol < 0) timeCol = 0;
            List<Integer> numericCols = new ArrayList<>();
            for (int c = 0; c < cols; c++) {
                if (c == timeCol) continue;
                // 首个数据行为数值的列才进入
                Row r1 = sheet.getRow(1);
                if (r1 == null) break;
                String v = fmt.formatCellValue(r1.getCell(c)).trim();
                if (!v.isEmpty() && isFiniteNumber(v)) numericCols.add(c);
            }
            if (numericCols.size() > 10) numericCols = numericCols.subList(0, 10);
            total = Math.max(sheet.getLastRowNum(), 0);
            int maxPoints = 1200;
            int step = total <= maxPoints ? 1 : (int) Math.ceil((double) total / maxPoints);
            // 一次遍历收集
            int kept = 0;
            List<double[]> timeBuf = new ArrayList<>();
            List<List<Double>> colBuf = new ArrayList<>();
            for (int k = 0; k < numericCols.size(); k++) colBuf.add(new ArrayList<>());
            List<Double> tBuf = new ArrayList<>();
            for (int r = 1; r <= total; r += step) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                String tv = fmt.formatCellValue(row.getCell(timeCol)).trim();
                double t = isFiniteNumber(tv) ? Double.parseDouble(tv) : r;
                tBuf.add(t);
                for (int k = 0; k < numericCols.size(); k++) {
                    String v = fmt.formatCellValue(row.getCell(numericCols.get(k))).trim();
                    colBuf.get(k).add(isFiniteNumber(v) ? Double.parseDouble(v) : null);
                }
                kept++;
            }
            for (int k = 0; k < numericCols.size(); k++) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("name", headers.get(numericCols.get(k)));
                s.put("t", tBuf);
                s.put("y", colBuf.get(k));
                series.add(s);
            }
            out.put("step", step);
            out.put("keptPoints", kept);
        }
        out.put("series", series);
        out.put("rowCount", total);
        return out;
    }

    private boolean isFiniteNumber(String s) {
        if (s == null || s.isEmpty()) return false;
        try { double d = Double.parseDouble(s); return Double.isFinite(d); } catch (NumberFormatException e) { return false; }
    }

    /** 读xlsx指定sheet为 Map 列表(表头为key,最多maxRows行;sheet不存在返回空表)。 */
    private List<Map<String, Object>> readSheetMaps(File xlsx, String sheetName, int maxRows) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (InputStream in = Files.newInputStream(xlsx.toPath()); Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheet(sheetName);
            if (sheet == null) return out;
            DataFormatter fmt = new DataFormatter();
            Row hr = sheet.getRow(0);
            if (hr == null) return out;
            int cols = (int) Math.min(hr.getLastCellNum(), 30);
            List<String> headers = new ArrayList<>();
            for (int c = 0; c < cols; c++) headers.add(fmt.formatCellValue(hr.getCell(c)).trim());
            int last = Math.min(sheet.getLastRowNum(), maxRows);
            for (int r = 1; r <= last; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                boolean any = false;
                for (int c = 0; c < headers.size(); c++) {
                    String v = fmt.formatCellValue(row.getCell(c)).trim();
                    if (!v.isEmpty()) any = true;
                    m.put(headers.get(c), v);
                }
                if (any) out.add(m);
            }
        } catch (Exception e) {
            log.warn("读sheet失败 {}:{} -> {}", xlsx.getName(), sheetName, e.getMessage());
        }
        return out;
    }

    @ApiOperation("交付Excel指定sheet读取(01-22/04-11燃油偏置按测量燃油量横轴等):任务确定性交付Excel(result.output.excelFile)的指定表,默认MeasurementBias")
    @GetMapping("/projects/{pid}/tasks/{tid}/delivery-sheet")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> deliverySheet(@PathVariable("pid") String pid,
                                                     @PathVariable("tid") String tid,
                                                     @org.springframework.web.bind.annotation.RequestParam(value = "sheet", required = false, defaultValue = "MeasurementBias") String sheet) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String excel = null;
            if (t.getResult() instanceof Map) {
                Object output = ((Map<?, ?>) t.getResult()).get("output");
                if (output instanceof Map) {
                    Object ef = ((Map<?, ?>) output).get("excelFile");
                    if (ef != null) excel = String.valueOf(ef);
                }
            }
            // C++ 引擎的结果摘要把交付 Excel 写成顶层 workbook(无 MATLAB output.excelFile 层),
            // 这里做同义兜底,避免 C++ 模式下交付表读取被误判为"尚未生成"。
            if ((excel == null || excel.isEmpty() || !new File(excel).isFile())
                    && t.getResult() instanceof Map) {
                Object wb = ((Map<?, ?>) t.getResult()).get("workbook");
                if (wb != null && new File(String.valueOf(wb)).isFile()) excel = String.valueOf(wb);
            }
            if (excel == null || excel.isEmpty() || !new File(excel).isFile()) {
                return Result.error("确定性交付Excel尚未生成;辨识完成后自动写入");
            }
            File f = new File(excel);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("excelFile", excel);
            out.put("sheet", sheet);
            out.put("sheetNames", readSheetNames(f));
            out.put("rows", readSheetMaps(f, sheet, 200));
            return Result.success(out);
        } catch (Exception e) {
            return Result.error("读交付表失败: " + e.getMessage());
        }
    }

    private List<String> readSheetNames(File xlsx) {
        List<String> names = new ArrayList<>();
        try (InputStream in = Files.newInputStream(xlsx.toPath()); Workbook wb = WorkbookFactory.create(in)) {
            for (int i = 0; i < wb.getNumberOfSheets(); i++) names.add(wb.getSheetName(i));
        } catch (Exception e) { /* 忽略 */ }
        return names;
    }

    @ApiOperation("任务结果附属文件文本读取(03-09训练拟合曲线CSV等):kind=result里的文件字段名,白名单trainingFitCsv;返回CSV/文本原文(限4MB)")
    @GetMapping("/projects/{pid}/tasks/{tid}/result-file")
    @RequirePermission(Permission.READ)
    public org.springframework.http.ResponseEntity<?> resultFile(@PathVariable("pid") String pid,
                                                                 @PathVariable("tid") String tid,
                                                                 @org.springframework.web.bind.annotation.RequestParam(value = "kind", required = false, defaultValue = "trainingFitCsv") String kind) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return org.springframework.http.ResponseEntity.badRequest().body(Result.error(denied));
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return org.springframework.http.ResponseEntity.badRequest().body(Result.error("任务不存在"));
            if (!"trainingFitCsv".equals(kind)) {
                return org.springframework.http.ResponseEntity.badRequest().body(Result.error("不支持的结果文件类型: " + kind));
            }
            Object res = t.getResult();
            String path = null;
            if (res instanceof Map) {
                Object o = ((Map<?, ?>) res).get(kind);
                if (o != null) path = String.valueOf(o);
            }
            if (path == null || path.isEmpty()) {
                return org.springframework.http.ResponseEntity.status(404).body(Result.error("结果文件尚未生成;辨识完成后自动写入"));
            }
            File f = new File(path);
            if (!f.isFile()) return org.springframework.http.ResponseEntity.status(404)
                    .body(Result.error("结果文件不存在: " + f.getName()));
            if (f.length() > 4L * 1024 * 1024) return org.springframework.http.ResponseEntity.badRequest()
                    .body(Result.error("文件过大(>4MB),请直接在输出目录查看: " + f.getName()));
            String text = com.tsinghua.matlab.MatlabCharset.read(f.toPath());
            return org.springframework.http.ResponseEntity.ok()
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .body(text);
        } catch (Exception e) {
            return org.springframework.http.ResponseEntity.badRequest().body(Result.error("读取结果文件失败: " + e.getMessage()));
        }
    }

    /** 模型交付Excel缺失时按文件库索引(model类,refId=模型id)从 IginX 分块备份恢复到文件库副本路径,
     *  并回写 ModelAsset.deliveryWorkbookFile(与 IginX 模型清单行 archiveJson 同步)。
     *  登记模型时交付文件已由 registerModelDeliveryToLibrary+FileBackupService 分块备份进 IginX;
     *  重新部署覆盖 project/ 后据此还原——"写入iginx时备份,缺失时从iginx下载"闭环。 */
    private File ensureModelDeliveryFile(String pid, EngineModels.ModelAsset m) {
        File f = m.getDeliveryWorkbookFile() == null ? null : new File(m.getDeliveryWorkbookFile());
        if (f != null && f.isFile()) return f;
        if (fileBackupService == null || m.getId() == null) return f;
        for (FileLibraryEntity e : fileLibraryMetaService.queryByRefId(m.getId())) {
            if (e.getPath() == null || !"model".equals(e.getCategory())) continue;
            try {
                File restored = fileBackupService.resolve(e);
                if (restored != null && restored.isFile()) {
                    m.setDeliveryWorkbookFile(restored.getAbsolutePath());
                    store.saveModel(m); // 回写路径,并同步 IginX 模型清单行
                    log.info("模型交付Excel已从IginX备份恢复并回写: model={} -> {}", m.getId(), restored);
                    return restored;
                }
            } catch (Exception be) {
                log.warn("模型交付Excel从IginX恢复失败: model={} entry={}", m.getId(), e.getName(), be);
            }
        }
        return f;
    }

    @ApiOperation("把任务结果保存为模型成果")
    @PostMapping("/projects/{pid}/tasks/{tid}/save-model")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.ModelAsset> saveModel(@PathVariable("pid") String pid,
                                                     @PathVariable("tid") String tid,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) return Result.error("任务不存在");
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            if (!EngineModels.ModelingTask.ST_COMPLETED.equals(t.getStatus())) {
                return Result.error("任务尚未完成,不能保存模型成果");
            }
            String routeHint = "steady".equals(t.getRoute()) ? "steady" : "transient_instant";
            String excel;
            String sourceBusiness;
            String stage;
            String parentModelId = null;
            if ("flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind())
                    || "evolution".equals(t.getKind())) {
                // F3飞参/自演化模型:delivery/model.xlsx;阶段按kind。
                // run阶段输出目录是<f3-xx>-run-<时间戳>(f3Exec:run必须用全新批次目录),
                // 交付Excel在兄弟目录里,登记时需一并扫描取最新
                String sub = "flight_steady".equals(t.getKind()) ? "f3-steady"
                        : "flight_transient".equals(t.getKind()) ? "f3-transient" : "evolution";
                File workDir = store.taskWorkDir(pid, tid);
                excel = findF3DeliveryWorkbook(new File(workDir, sub));
                File[] runDirs = workDir.listFiles((d, n) -> n.startsWith(sub + "-run-") && new File(d, n).isDirectory());
                if (runDirs != null) {
                    for (File rd : runDirs) {
                        String cand = findF3DeliveryWorkbook(rd);
                        if (cand != null) {
                            File cf = new File(cand);
                            if (excel == null || cf.lastModified() > new File(excel).lastModified()) excel = cand;
                        }
                    }
                }
                sourceBusiness = "evolution".equals(t.getKind()) ? "模型自演化"
                        : "flight_transient".equals(t.getKind()) ? "过渡态飞参建模" : "稳态飞参建模";
                stage = "evolution".equals(t.getKind()) ? "自演化"
                        : "flight_transient".equals(t.getKind()) ? "F3 瞬态" : "F3 稳态";
                parentModelId = t.getParentModelId();
            } else if ("transient_update".equals(t.getKind())) {
                // TC27瞬态更新模型:组合瞬态模型在tc27-transient目录;阶段2.7瞬态
                excel = findTc27DeliveryWorkbook(new File(store.taskWorkDir(pid, tid), "tc27-transient"));
                sourceBusiness = "瞬态试车建模";
                stage = "2.7 瞬态更新";
                parentModelId = t.getTransientUpstreamModelId();
            } else if ("steady_update".equals(t.getKind())) {
                // TC27更新模型:交付Excel在tc27目录;溯源父模型,阶段2.7数据更新
                excel = findTc27DeliveryWorkbook(new File(store.taskWorkDir(pid, tid), "tc27"));
                sourceBusiness = "新试车数据更新";
                stage = "2.7 数据更新";
                parentModelId = t.getUpstreamModelId();
            } else {
                excel = findDeliveryWorkbook(new File(store.taskWorkDir(pid, tid), "output"), routeHint);
                sourceBusiness = "稳态试车建模";
                stage = "2.4 基础建模";
            }
            EngineModels.ModelAsset m = new EngineModels.ModelAsset();
            m.setProjectId(pid);
            m.setTaskId(tid);
            m.setName(body != null && body.get("name") != null ? (String) body.get("name")
                    : t.getName() + "-模型");
            m.setSourceBusiness(sourceBusiness);
            m.setStage(stage);
            m.setRoute("steady".equals(t.getRoute()) ? "稳态方程" : "瞬态时刻方程");
            m.setDeliveryWorkbookFile(excel);
            m.setMetrics(t.getResult() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(t.getResult()));
            // 溯源字段(图02-03):训练/测试数据、结果状态;测试可为空,不影响交付
            m.setTrainingFile(t.getTrainingFile());
            m.setTestFile(t.getTestFile());
            m.setParentModelId(parentModelId);
            m.setResultStatus(resolveResultStatus(t));
            EngineModels.EngineProject p = store.getProject(pid);
            m.setEngineId(p == null ? null : p.getEngineId());
            return Result.success(store.saveModel(m));
        } catch (IOException e) {
            return Result.error("保存模型成果失败: " + e.getMessage());
        }
    }

    /** TC27交付Excel:tc27目录深度2内最新.xlsx。 */
    private String findTc27DeliveryWorkbook(File dir) {
        if (!dir.isDirectory()) return null;
        File best = null;
        File[] level0 = dir.listFiles(File::isFile);
        if (level0 != null) for (File f : level0) {
            if (f.getName().toLowerCase().endsWith(".xlsx")
                    && (best == null || f.lastModified() > best.lastModified())) best = f;
        }
        File[] level1 = dir.listFiles(File::isDirectory);
        if (level1 != null) for (File d : level1) {
            File[] fs = d.listFiles((dd, n) -> n.toLowerCase().endsWith(".xlsx"));
            if (fs != null) for (File f : fs) {
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
        }
        return best != null ? best.getAbsolutePath() : null;
    }

    /** F3交付Excel:结果子目录深度3内最新.xlsx。 */
    private String findF3DeliveryWorkbook(File dir) {
        if (!dir.isDirectory()) return null;
        // 模型成果必须登记为可执行父模型交付(model.xlsx,含Model工作表)。results.xlsx是结果Excel,
        // 通常比model.xlsx晚生成,若按lastModified取最新会误选它,导致下游flight父模型报
        // 「工作表名称 'Model' 不存在」。优先取model.xlsx,其次按表名探测含Model表的交付。
        File best = null;
        try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(dir.toPath(), 3)) {
            java.util.List<File> xlsxs = walk.map(Path::toFile)
                    .filter(f -> f.isFile() && f.getName().toLowerCase().endsWith(".xlsx"))
                    .collect(java.util.stream.Collectors.toList());
            for (File f : xlsxs) if (f.getName().equalsIgnoreCase("model.xlsx")) return f.getAbsolutePath();
            for (File f : xlsxs) if (hasModelSheet(f)) return f.getAbsolutePath();
            best = xlsxs.stream().max(Comparator.comparingLong(File::lastModified)).orElse(null);
        } catch (IOException e) {
            log.warn("扫描F3交付目录失败: {}", dir, e);
        }
        return best != null ? best.getAbsolutePath() : null;
    }

    /** 轻量探测xlsx是否含Model工作表(只读workbook.xml,不依赖Excel COM)。 */
    private boolean hasModelSheet(File xlsx) {
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(xlsx)) {
            java.util.zip.ZipEntry e = z.getEntry("xl/workbook.xml");
            if (e == null) return false;
            byte[] b = new byte[8192];
            StringBuilder sb = new StringBuilder();
            try (java.io.InputStream in = z.getInputStream(e)) {
                int n;
                while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
            return sb.toString().contains("name=\"Model\"");
        } catch (Exception e) {
            return false;
        }
    }

    /** 结果状态:已交付 | 诊断(未收敛但有效仍可交付,convergenceDoesNotBlockDelivery)。 */
    private String resolveResultStatus(EngineModels.ModelingTask t) {
        try {
            if (t.getResultDetailFile() != null) {
                File f = new File(t.getResultDetailFile());
                if (f.exists()) {
                    Map<String, Object> detail = new com.fasterxml.jackson.databind.ObjectMapper().readValue(f, Map.class);
                    Object acc = detail.get("acceptance");
                    if (acc instanceof Map) {
                        Object eligible = ((Map<?, ?>) acc).get("deliveryEligible");
                        if (Boolean.FALSE.equals(eligible)) return "诊断(未收敛但有效)";
                    }
                }
            }
        } catch (Exception ignore) {
        }
        return "已交付";
    }

    @ApiOperation("模型成果列表")
    @GetMapping("/projects/{pid}/models")
    @RequirePermission(Permission.READ)
    public Result<List<EngineModels.ModelAsset>> listModels(@PathVariable("pid") String pid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            // 关系表 archiveJson 已是模型成果全文:直接由字段还原,不再回读 models/*.json;
            // 旧部署尚无归档行时才回退文件,保证升级平滑。
            List<EngineModels.ModelAsset> fromArchive = modelRecordService.listModelsFromArchive(pid);
            List<EngineModels.ModelAsset> models = fromArchive.isEmpty() ? store.listModels(pid) : fromArchive;
            // 交付Excel缺失(重新部署覆盖project/)时按文件库IginX分块备份恢复并回写路径,
            // 使模型成果列表/预测下拉/下载一次可用;"写入iginx时备份,缺失时从iginx下载"
            for (EngineModels.ModelAsset m : models) ensureModelDeliveryFile(pid, m);
            return Result.success(models);
        } catch (IOException e) {
            return Result.error("读取模型成果失败: " + e.getMessage());
        }
    }

    @ApiOperation("下载模型成果交付文件(Excel)")
    @GetMapping("/projects/{pid}/models/{mid}/file")
    @RequirePermission(Permission.READ)
    public javax.servlet.http.HttpServletResponse downloadModelFile(@PathVariable("pid") String pid,
                                                                    @PathVariable("mid") String mid,
                                                                    javax.servlet.http.HttpServletResponse resp) throws IOException {
        String denied = accessDenied(store.getProject(pid));
        if (denied != null) {
            resp.sendError(javax.servlet.http.HttpServletResponse.SC_FORBIDDEN, denied);
            return resp;
        }
        EngineModels.ModelAsset m = null;
        for (EngineModels.ModelAsset it : store.listModels(pid)) {
            if (mid.equals(it.getId())) { m = it; break; }
        }
        if (m == null) {
            for (EngineModels.ModelAsset it : modelRecordService.listModelsFromArchive(pid)) {
                if (mid.equals(it.getId())) { m = it; break; }
            }
        }
        if (m != null) ensureModelDeliveryFile(pid, m); // 本地缺失先从IginX备份恢复
        File f = m == null || m.getDeliveryWorkbookFile() == null ? null : new File(m.getDeliveryWorkbookFile());
        if (f == null || !f.exists()) {
            resp.sendError(javax.servlet.http.HttpServletResponse.SC_NOT_FOUND, "交付文件不存在");
            return resp;
        }
        resp.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        resp.setHeader("Content-Disposition", "attachment; filename=\""
                + new File(f.getName()).getName().replaceAll("[^A-Za-z0-9._-]", "_") + "\"");
        resp.setContentLengthLong(f.length());
        java.nio.file.Files.copy(f.toPath(), resp.getOutputStream());
        return resp;
    }

    @ApiOperation("发起输出预测(F-08;body: {inputs}单工况 或 {conditions:[{id,inputs}]}多工况, uqRecordId可选)")
    @PostMapping("/projects/{pid}/predict")
    @RequirePermission(Permission.CREATE)
    public Result<EngineModels.PredictionRecord> runPrediction(@PathVariable("pid") String pid,
                                                               @RequestParam("modelAssetId") String modelAssetId,
                                                               @RequestBody Map<String, Object> body) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            EngineModels.ModelAsset asset = null;
            for (EngineModels.ModelAsset m : store.listModels(pid)) {
                if (modelAssetId.equals(m.getId())) { asset = m; break; }
            }
            if (asset == null || asset.getDeliveryWorkbookFile() == null
                    || !new File(asset.getDeliveryWorkbookFile()).exists()) {
                return Result.error("模型交付文件不存在;请重新登记模型成果");
            }
            Map<String, Object> bodyMap = body == null ? new LinkedHashMap<>() : body;
            EngineModels.PredictionRecord rec = new EngineModels.PredictionRecord();
            rec.setProjectId(pid);
            rec.setModelAssetId(asset.getId());
            rec.setModelName(asset.getName());
            rec.setModelFile(asset.getDeliveryWorkbookFile());
            rec.setStatus(EngineModels.PredictionRecord.ST_EXECUTING);
            rec.setMessage("预测执行中");
            rec.setCreatedAt(System.currentTimeMillis());
            rec.setUqRecordId(bodyMap.get("uqRecordId") == null ? null
                    : String.valueOf(bodyMap.get("uqRecordId")));

            // 多工况 conditions:[{id,inputs}] ;单工况 inputs 兼容
            Object conds = bodyMap.get("conditions");
            List<Map<String, Object>> inputs = new ArrayList<>();
            if (conds instanceof List) {
                int i = 0;
                for (Object o : (List<?>) conds) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> cm = (Map<?, ?>) o;
                    Map<String, Object> in = normalizePredictInputs((Map<String, Object>) cm.get("inputs"));
                    String id = cm.get("id") != null ? String.valueOf(cm.get("id"))
                            : String.format("P%02d", ++i);
                    in.put("_cid", id);
                    inputs.add(in);
                }
            }
            if (inputs.isEmpty()) {
                Map<String, Object> in = normalizePredictInputs(bodyMap);
                in.put("_cid", "P01");
                inputs.add(in);
            }
            for (Map<String, Object> in : inputs) {
                EngineModels.PredictionCondition c = new EngineModels.PredictionCondition();
                String cid = String.valueOf(in.remove("_cid"));
                c.setId(cid);
                c.setInputs(in);
                c.setStatus("EXECUTING");
                rec.getConditions().add(c);
            }
            if (!rec.getConditions().isEmpty()) {
                rec.setInputs(rec.getConditions().get(0).getInputs());
            }
            store.savePrediction(rec);
            return Result.success(tc24Service.runPrediction(rec));
        } catch (Exception e) {
            log.error("发起输出预测失败", e);
            return Result.error("发起输出预测失败: " + e.getMessage());
        }
    }

    @ApiOperation("UQ评估日志流(SSE推送实时日志)")
    @GetMapping(value = "/projects/{pid}/tasks/{tid}/uq-log-stream")
    @RequirePermission(Permission.READ)
    public SseEmitter uqLogStream(@PathVariable("pid") String pid,
                                  @PathVariable("tid") String tid) {
        try {
            SseEmitter emitter = new SseEmitter(Long.MAX_VALUE);
            // 自演化/稳态飞参UQ日志写在F3FlightService缓冲里;TC24/TC27写在Tc24Service。
            // 原来一律订阅TC24,F3通道的UQ实时日志始终为空——按kind分流。
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            boolean f3Channel = t != null && ("evolution".equals(t.getKind())
                    || "flight_steady".equals(t.getKind()) || "flight_transient".equals(t.getKind()));
            if (f3Channel) f3FlightService.subscribeUqLogs(tid, emitter);
            else tc24Service.subscribeUqLogs(tid, emitter);
            return emitter;
        } catch (Exception e) {
            log.error("创建UQ日志流失败", e);
            return new SseEmitter(0L);
        }
    }

    /** 补全 inletBoundaryMode(未显式给定时按字段推断),校验数值。 */
    private Map<String, Object> normalizePredictInputs(Map<String, Object> raw) {
        Map<String, Object> in = raw == null ? new LinkedHashMap<>() : new LinkedHashMap<>(raw);
        if (!in.containsKey("inletBoundaryMode")) {
            Object alt = in.get("Altitude");
            in.put("inletBoundaryMode", alt != null && !String.valueOf(alt).isEmpty() ? 3
                    : (in.containsKey("Pt1") ? 1 : 2));
        }
        return in;
    }

    @ApiOperation("下载预测输出Excel(按工况;cond缺省取最后一个完成的工况)")
    @GetMapping("/projects/{pid}/predictions/{recId}/export")
    @RequirePermission(Permission.READ)
    public javax.servlet.http.HttpServletResponse exportPrediction(@PathVariable("pid") String pid,
                                                                   @PathVariable("recId") String recId,
                                                                   @RequestParam(value = "cond", required = false) String cond,
                                                                   javax.servlet.http.HttpServletResponse resp) throws IOException {
        String denied = accessDenied(store.getProject(pid));
        if (denied != null) {
            resp.sendError(javax.servlet.http.HttpServletResponse.SC_FORBIDDEN, denied);
            return resp;
        }
        EngineModels.PredictionRecord target = null;
        for (EngineModels.PredictionRecord r : store.listPredictions(pid)) {
            if (recId.equals(r.getId())) { target = r; break; }
        }
        if (target == null) {
            resp.sendError(javax.servlet.http.HttpServletResponse.SC_NOT_FOUND, "预测记录不存在");
            return resp;
        }
        File excel = null;
        List<EngineModels.PredictionCondition> list = target.getConditions();
        if (list != null) {
            for (int i = list.size() - 1; i >= 0; i--) {
                EngineModels.PredictionCondition c = list.get(i);
                if (cond != null && !cond.isEmpty() && !cond.equals(c.getId())) continue;
                if (c.getExcelFile() != null && new File(c.getExcelFile()).exists()) { excel = new File(c.getExcelFile()); break; }
            }
        }
        if (excel == null) {
            resp.sendError(javax.servlet.http.HttpServletResponse.SC_NOT_FOUND, "该记录尚无输出Excel");
            return resp;
        }
        resp.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        resp.setHeader("Content-Disposition", "attachment; filename=\""
                + excel.getName().replaceAll("[^A-Za-z0-9._-]", "_") + "\"");
        resp.setContentLengthLong(excel.length());
        java.nio.file.Files.copy(excel.toPath(), resp.getOutputStream());
        return resp;
    }

    @ApiOperation("输出预测记录列表")
    @GetMapping("/projects/{pid}/predictions")
    @RequirePermission(Permission.READ)
    public Result<List<EngineModels.PredictionRecord>> listPredictions(@PathVariable("pid") String pid) {
        try {
            String denied = accessDenied(store.getProject(pid));
            if (denied != null) return Result.error(denied);
            return Result.success(store.listPredictions(pid));
        } catch (IOException e) {
            return Result.error("读取预测记录失败: " + e.getMessage());
        }
    }

    /** 交付 Excel:优先 2p4_deterministic_<route>(路线必须与任务一致,否则UQ报RouteMismatch);递归查找。 */
    private String findDeliveryWorkbook(File outputDir, String routeHint) {
        File best = findWorkbookRecursive(outputDir, 0, routeHint);
        return best == null ? null : best.getAbsolutePath();
    }

    private File findWorkbookRecursive(File dir, int depth, String routeHint) {
        if (dir == null || depth > 4 || !dir.isDirectory()) return null;
        File routeMatch = null, fallback = null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isDirectory()) {
                File sub = findWorkbookRecursive(f, depth + 1, routeHint);
                if (sub != null && routeMatch == null) routeMatch = sub;
            } else if (f.getName().endsWith(".xlsx")) {
                String name = f.getName();
                if (name.startsWith("2p4_deterministic_" + routeHint)) return f;
                if (name.startsWith("2p4_deterministic") && routeMatch == null) routeMatch = f;
                if (fallback == null) fallback = f;
            }
        }
        return routeMatch != null ? routeMatch : fallback;
    }

    /* ---------- 任务/会话状态 SSE 通知流(轮询的推送化):服务端1s指纹比对,变化才发chg,前端收到后自行拉取一次 ---------- */

    private static final com.fasterxml.jackson.databind.ObjectMapper OM_TASK = new com.fasterxml.jackson.databind.ObjectMapper();
    private final java.util.concurrent.CopyOnWriteArrayList<Object[]> taskSubs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.ScheduledExecutorService taskPump =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> { Thread t = new Thread(r, "wb-task-pump"); t.setDaemon(true); return t; });
    private volatile boolean taskPumpStarted = false;

    private synchronized void ensureTaskPump() {
        if (!taskPumpStarted) {
            taskPumpStarted = true;
            taskPump.scheduleWithFixedDelay(this::pumpTaskChanges, 1000, 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private void pumpTaskChanges() {
        for (Object[] sub : taskSubs) {
            org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                    (org.springframework.web.servlet.mvc.method.annotation.SseEmitter) sub[0];
            String pid = (String) sub[1], tid = (String) sub[2], kind = (String) sub[3];
            try {
                String json;
                if ("testbench".equals(kind)) {
                    json = OM_TASK.writeValueAsString(testbenchService.taskStatus(pid, tid));
                } else {
                    EngineModels.ModelingTask t = store.getTask(pid, tid);
                    if (t == null) {
                        finishTaskSub(sub);
                        continue;
                    }
                    // 与/status同一口径:F3通道UQ陈旧执行态在推送前对账,避免把卡死状态推给前端
                    if ("evolution".equals(t.getKind()) || "flight_steady".equals(t.getKind())) {
                        f3FlightService.reconcileStaleUq(t);
                    } else {
                        tc24Service.reconcileStaleUq(t);
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("task", t);
                    java.util.List<String> tail = tc24Service.logTail(tid);
                    if (tail == null || tail.isEmpty()) tail = f3FlightService.logTail(tid);
                    payload.put("logTail", tail);
                    json = OM_TASK.writeValueAsString(payload);
                }
                String fp = Integer.toString(json.hashCode()) + ':' + json.length();
                if (!fp.equals((String) sub[4])) {
                    sub[4] = fp;
                    em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                            .name("chg").data(json));
                }
            } catch (java.io.IOException io) {
                taskSubs.remove(sub);
                try { em.complete(); } catch (Exception ignore) { }
            } catch (Exception e) {
                log.debug("任务状态SSE泵异常(下周期重试): {}", e.getMessage());
            }
        }
    }

    private void finishTaskSub(Object[] sub) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                (org.springframework.web.servlet.mvc.method.annotation.SseEmitter) sub[0];
        try {
            em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                    .name("end").data("task_removed"));
        } catch (Exception ignore) { }
        taskSubs.remove(sub);
        try { em.complete(); } catch (Exception ignore) { }
    }

    private org.springframework.web.servlet.mvc.method.annotation.SseEmitter openTaskSub(
            String pid, String tid, String kind) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        Object[] sub = new Object[]{ em, pid, tid, kind, "" };
        taskSubs.add(sub);
        em.onCompletion(() -> taskSubs.remove(sub));
        em.onTimeout(() -> { taskSubs.remove(sub); try { em.complete(); } catch (Exception ignore) { } });
        ensureTaskPump();
        return em;
    }

    @ApiOperation("建模任务状态SSE通知流(指纹变化才推chg;EventSource失败前端回退轮询)")
    @GetMapping(value = "/projects/{pid}/tasks/{tid}/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission(Permission.READ)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter taskStream(
            @PathVariable("pid") String pid, @PathVariable("tid") String tid) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        try {
            EngineModels.ModelingTask t = store.getTask(pid, tid);
            if (t == null) throw new IllegalStateException("任务不存在");
            return openTaskSub(pid, tid, "task");
        } catch (Exception e) {
            try {
                em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                        .name("err").data(e.getMessage() == null ? "stream unavailable" : e.getMessage()));
                em.complete();
            } catch (Exception ignore) { }
            return em;
        }
    }

    @ApiOperation("试车台任务(全模式/起动停/设计点)状态SSE通知流")
    @GetMapping(value = "/projects/{pid}/testbench/{taskId}/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission(Permission.READ)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter testbenchTaskStream(
            @PathVariable("pid") String pid, @PathVariable("taskId") String taskId) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        try {
            testbenchService.taskStatus(pid, taskId); // 探活:任务缺失直接走err
            return openTaskSub(pid, taskId, "testbench");
        } catch (Exception e) {
            try {
                em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                        .name("err").data(e.getMessage() == null ? "stream unavailable" : e.getMessage()));
                em.complete();
            } catch (Exception ignore) { }
            return em;
        }
    }
}
