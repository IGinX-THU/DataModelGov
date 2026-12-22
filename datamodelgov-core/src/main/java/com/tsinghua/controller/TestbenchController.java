package com.tsinghua.controller;

import com.tsinghua.auth.annotation.RequirePermission;
import com.tsinghua.auth.enums.Permission;
import com.tsinghua.engine.TestbenchService;
import com.tsinghua.model.Result;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.net.URLEncoder;
import java.util.List;
import java.util.Map;

/**
 * 数字试车台API(第四批):
 *   F-11 全模式人工操纵仿真(/fullmode/*,sht_fullmode_session 会话合同);
 *   F-09 设计点配置 与 F-10 起动停车模型构造(/tasks/*,一次性任务)。
 */
@Api(tags = "工作台-数字试车台")
@Slf4j
@RestController
@RequestMapping("/api/engine/projects/{pid}/testbench")
@CrossOrigin
public class TestbenchController {

    @Autowired
    private TestbenchService testbenchService;

    @Autowired
    private com.tsinghua.engine.EngineTestbenchRecordService testbenchRecordService;

    /* ---------- F-11 全模式会话 ---------- */

    @ApiOperation("全模式:发起准备(异步;专用引擎prepare+begin)")
    @PostMapping("/fullmode/prepare")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> fmPrepare(@PathVariable("pid") String pid,
                                                 @RequestBody Map<String, Object> cfg) {
        try {
            cfg.put("engineId", String.valueOf(cfg.getOrDefault("engineId", "ENGINE-001")));
            return Result.success(testbenchService.fullmodePrepare(pid, cfg));
        } catch (Exception e) {
            log.error("全模式准备发起失败", e);
            return Result.error("发起全模式准备失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:开始/继续推进(分块advance,块间处理命令)")
    @PostMapping("/fullmode/run")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> fmRun(@PathVariable("pid") String pid) {
        try {
            return Result.success(testbenchService.fullmodeRun(pid));
        } catch (Exception e) {
            return Result.error("发起全模式运行失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:会话状态(phase+status.json live)")
    @GetMapping("/fullmode/status")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> fmStatus(@PathVariable("pid") String pid) {
        try {
            return Result.success(testbenchService.fullmodeStatus(pid));
        } catch (Exception e) {
            return Result.error("读取全模式状态失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:命令(pause/stop/select_throttle/start/set_np_gear/apply_load等)")
    @PostMapping("/fullmode/command")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> fmCommand(@PathVariable("pid") String pid,
                                                 @RequestBody Map<String, Object> body) {
        try {
            return Result.success(testbenchService.fullmodeCommand(pid,
                    String.valueOf(body.get("kind")), body.get("value")));
        } catch (Exception e) {
            return Result.error("全模式命令失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:关闭会话")
    @PostMapping("/fullmode/close")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> fmClose(@PathVariable("pid") String pid) {
        try {
            return Result.success(testbenchService.fullmodeClose(pid));
        } catch (Exception e) {
            return Result.error("全模式会话关闭失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:历史会话列表")
    @GetMapping("/fullmode/sessions")
    @RequirePermission(Permission.READ)
    public Result<List<Map<String, Object>>> fmSessions(@PathVariable("pid") String pid) {
        try {
            return Result.success(testbenchService.fullmodeSessions(pid));
        } catch (Exception e) {
            return Result.error("读取全模式会话列表失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:从历史会话快照恢复(效果image166~169)")
    @PostMapping("/fullmode/restore")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> fmRestore(@PathVariable("pid") String pid,
                                                 @RequestBody Map<String, Object> body) {
        try {
            String runId = String.valueOf(body.get("runId"));
            if (runId == null || runId.isEmpty() || "null".equals(runId)) {
                return Result.error("缺少runId");
            }
            return Result.success(testbenchService.fullmodeRestore(pid, runId));
        } catch (Exception e) {
            return Result.error("快照恢复失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台记录清单分页(SQL;kind=fullmode取全模式会话,其余取设计点/起停任务;原全量接口保留)")
    @GetMapping("/records/list")
    @RequirePermission(Permission.READ)
    public Result<List<com.tsinghua.entity.EngineTestbenchEntity>> pageRecords(
            @PathVariable("pid") String pid,
            @RequestParam(value = "kind", required = false) String kind,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "10") Integer pageSize) {
        backfillRecords(pid);
        return Result.success(testbenchRecordService.queryList(pid, pageNum, pageSize)
                .stream().filter(r -> kind == null || kind.isEmpty() || kind.equals(r.getKind()))
                .collect(java.util.stream.Collectors.toList()));
    }

    @ApiOperation("试车台记录总数(SQL;kind过滤与列表一致)")
    @GetMapping("/records/count")
    @RequirePermission(Permission.READ)
    public Result<Long> countRecords(@PathVariable("pid") String pid,
                                     @RequestParam(value = "kind", required = false) String kind) {
        backfillRecords(pid);
        if (kind == null || kind.isEmpty()) return Result.success(testbenchRecordService.countList(pid));
        return Result.success(testbenchRecordService.queryList(pid, null, null).stream()
                .filter(r -> kind.equals(r.getKind())).count());
    }

    /** 存量记录回填:清单表为空而文件索引存在时,把全模式会话与试车台任务同步进清单表;
     *  回填行带索引全文到 archiveJson(与 EngineProjectStore 一次序列化口径一致)。 */
    private void backfillRecords(String pid) {
        try {
            if (testbenchRecordService.countList(pid) > 0) return;
            for (Map<String, Object> idx : testbenchService.fullmodeSessions(pid)) {
                testbenchRecordService.upsertFromIndex(pid, idx, jsonOf(idx));
            }
            for (Map<String, Object> idx : testbenchService.listTasks(pid)) {
                testbenchRecordService.upsertFromIndex(pid, idx, jsonOf(idx));
            }
        } catch (Exception e) {
            log.warn("试车台记录清单回填失败: projectId={}", pid, e);
        }
    }

    /** 索引 Map → JSON 全文(清单行 archiveJson 回填用);失败返回 null(调用方保留旧归档)。 */
    private static String jsonOf(Map<String, Object> idx) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(idx);
        } catch (Exception e) {
            return null;
        }
    }

    @ApiOperation("全模式:历史结果(result.json)")
    @GetMapping("/fullmode/sessions/{runId}/result")
    @RequirePermission(Permission.READ)
    public Result<Object> fmResult(@PathVariable("pid") String pid,
                                   @PathVariable("runId") String runId) {
        try {
            Map<String, Object> r = testbenchService.fullmodeResult(pid, runId);
            if (r == null) return Result.error("结果尚未生成(运行结束并保存后可读)");
            return Result.success(r);
        } catch (Exception e) {
            return Result.error("读取全模式结果失败: " + e.getMessage());
        }
    }

    @ApiOperation("全模式:下载交付Excel")
    @GetMapping("/fullmode/sessions/{runId}/excel")
    @RequirePermission(Permission.READ)
    public ResponseEntity<FileSystemResource> fmExcel(@PathVariable("pid") String pid,
                                                      @PathVariable("runId") String runId) {
        try {
            File f = testbenchService.fullmodeExcel(pid, runId);
            if (f == null || !f.exists()) return ResponseEntity.notFound().build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename*=UTF-8''" + URLEncoder.encode(f.getName(), "UTF-8"))
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(new FileSystemResource(f));
        } catch (Exception e) {
            return ResponseEntity.notFound().build();
        }
    }

    /* ---------- F-09 设计点 / F-10 起动停车 ---------- */

    @ApiOperation("发起试车台任务(kind=design_point|startstop;异步专用引擎)")
    @PostMapping("/tasks/{kind}/run")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> runTask(@PathVariable("pid") String pid,
                                               @PathVariable("kind") String kind,
                                               @RequestBody(required = false) Map<String, Object> cfg) {
        try {
            return Result.success(testbenchService.runTask(pid, kind,
                    cfg == null ? new java.util.LinkedHashMap<>() : cfg));
        } catch (Exception e) {
            log.error("试车台任务发起失败", e);
            return Result.error("发起试车台任务失败: " + e.getMessage());
        }
    }

    @ApiOperation("起动停车:保存模型及交付文件(异步受理;MATLAB导出1-3分钟,经/tasks/{taskId}/status轮询进度)")
    @PostMapping("/tasks/{taskId}/save-package")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> savePackage(@PathVariable("pid") String pid,
                                                   @PathVariable("taskId") String taskId,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        try {
            String name = body != null && body.get("name") != null ? String.valueOf(body.get("name")) : null;
            return Result.success(testbenchService.startstopSavePackage(pid, taskId, name));
        } catch (Exception e) {
            log.error("保存起停模型包失败", e);
            return Result.error("保存模型包失败: " + e.getMessage());
        }
    }

    @ApiOperation("设计点commit(时间备份后写原选定MDL并复现)")
    @PostMapping("/tasks/{taskId}/commit")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> commit(@PathVariable("pid") String pid,
                                              @PathVariable("taskId") String taskId) {
        try {
            return Result.success(testbenchService.commitDesignPoint(pid, taskId));
        } catch (Exception e) {
            return Result.error("设计点commit失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台任务状态(含结果JSON)")
    @GetMapping("/tasks/{taskId}/status")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> taskStatus(@PathVariable("pid") String pid,
                                                  @PathVariable("taskId") String taskId) {
        try {
            return Result.success(testbenchService.taskStatus(pid, taskId));
        } catch (Exception e) {
            return Result.error("读取任务状态失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台任务安全停止请求(阶段完成后协同中断;cancel=true撤销)")
    @PostMapping("/tasks/{taskId}/stop-request")
    @RequirePermission(Permission.CREATE)
    public Result<Map<String, Object>> stopRequest(@PathVariable("pid") String pid,
                                                   @PathVariable("taskId") String taskId,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        try {
            boolean cancel = body != null && Boolean.parseBoolean(String.valueOf(body.get("cancel")));
            return Result.success(testbenchService.requestTaskStop(pid, taskId, cancel));
        } catch (Exception e) {
            return Result.error("安全停止请求失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台任务产物清单(report_outputs等,相对任务目录)")
    @GetMapping("/tasks/{taskId}/artifacts")
    @RequirePermission(Permission.READ)
    public Result<List<Map<String, Object>>> taskArtifacts(@PathVariable("pid") String pid,
                                                           @PathVariable("taskId") String taskId) {
        try {
            return Result.success(testbenchService.taskArtifacts(pid, taskId));
        } catch (Exception e) {
            return Result.error("读取任务产物清单失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台任务产物内容(md/csv文本或png图片base64)")
    @GetMapping("/tasks/{taskId}/artifact")
    @RequirePermission(Permission.READ)
    public Result<Map<String, Object>> taskArtifact(@PathVariable("pid") String pid,
                                                    @PathVariable("taskId") String taskId,
                                                    @RequestParam("path") String path) {
        try {
            return Result.success(testbenchService.taskArtifact(pid, taskId, path));
        } catch (Exception e) {
            return Result.error("读取任务产物失败: " + e.getMessage());
        }
    }

    @ApiOperation("试车台任务列表")
    @GetMapping("/tasks")
    @RequirePermission(Permission.READ)
    public Result<List<Map<String, Object>>> tasks(@PathVariable("pid") String pid) {
        try {
            return Result.success(testbenchService.listTasks(pid));
        } catch (Exception e) {
            return Result.error("读取试车台任务列表失败: " + e.getMessage());
        }
    }

    /* ---------- 任务/全模式会话状态 SSE 通知流(指纹变化才推chg;前端轮询降为兜底) ---------- */

    private static final com.fasterxml.jackson.databind.ObjectMapper OM_TB = new com.fasterxml.jackson.databind.ObjectMapper();
    private final java.util.concurrent.CopyOnWriteArrayList<Object[]> tbSubs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.ScheduledExecutorService tbPump =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> { Thread t = new Thread(r, "tb-status-pump"); t.setDaemon(true); return t; });
    private volatile boolean tbPumpStarted = false;

    private synchronized void ensureTbPump() {
        if (!tbPumpStarted) {
            tbPumpStarted = true;
            tbPump.scheduleWithFixedDelay(this::pumpTbChanges, 1000, 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private void pumpTbChanges() {
        for (Object[] sub : tbSubs) {
            org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                    (org.springframework.web.servlet.mvc.method.annotation.SseEmitter) sub[0];
            String pid = (String) sub[1], taskId = (String) sub[2], kind = (String) sub[3];
            try {
                String json = "fm".equals(kind)
                        ? OM_TB.writeValueAsString(testbenchService.fullmodeStatus(pid))
                        : OM_TB.writeValueAsString(testbenchService.taskStatus(pid, taskId));
                String fp = Integer.toString(json.hashCode()) + ':' + json.length();
                if (!fp.equals((String) sub[4])) {
                    sub[4] = fp;
                    em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                            .name("chg").data(json));
                }
            } catch (java.io.IOException io) {
                tbSubs.remove(sub);
                try { em.complete(); } catch (Exception ignore) { }
            } catch (Exception e) {
                log.debug("试车台状态SSE泵异常(下周期重试): {}", e.getMessage());
            }
        }
    }

    private org.springframework.web.servlet.mvc.method.annotation.SseEmitter openTbSub(
            String pid, String taskId, String kind) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        Object[] sub = new Object[]{ em, pid, taskId, kind, "" };
        tbSubs.add(sub);
        em.onCompletion(() -> tbSubs.remove(sub));
        em.onTimeout(() -> { tbSubs.remove(sub); try { em.complete(); } catch (Exception ignore) { } });
        ensureTbPump();
        return em;
    }

    @ApiOperation("全模式会话状态SSE通知流(指纹变化才推chg;前端轮询降为兜底)")
    @GetMapping(value = "/fullmode/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission(Permission.READ)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter fullmodeStream(@PathVariable("pid") String pid) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        try {
            testbenchService.fullmodeStatus(pid); // 探活
            return openTbSub(pid, "fullmode", "fm");
        } catch (Exception e) {
            try {
                em.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                        .name("err").data(e.getMessage() == null ? "stream unavailable" : e.getMessage()));
                em.complete();
            } catch (Exception ignore) { }
            return em;
        }
    }

    @ApiOperation("试车台任务(起动停/设计点)状态SSE通知流")
    @GetMapping(value = "/tasks/{taskId}/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission(Permission.READ)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter tbTaskStream(
            @PathVariable("pid") String pid, @PathVariable("taskId") String taskId) {
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter em =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        try {
            testbenchService.taskStatus(pid, taskId); // 探活
            return openTbSub(pid, taskId, "task");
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
