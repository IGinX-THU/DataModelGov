package com.tsinghua.engine;

import com.tsinghua.auth.util.AuthUtil;
import com.tsinghua.entity.EnginePredictionEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 输出预测记录清单服务(EngineProjectStore.savePrediction 挂钩同步;清单分页查询)。 */
@Slf4j
@Service
public class EnginePredictionRecordService extends IginxListService<EnginePredictionEntity> {

    @Override
    protected String prefix() { return "relational_system.engine_predictions"; }

    @Override
    protected Class<EnginePredictionEntity> type() { return EnginePredictionEntity.class; }

    @Override
    protected String idColumn() { return "recId"; }

    @Override
    protected Long rowKeyOf(EnginePredictionEntity row) { return row.getCreateTime(); }

    /** 预测发起/状态变更后同步清单行(按 recId 覆写;无全文时保留已有归档)。 */
    public void upsertFromPrediction(EngineModels.PredictionRecord r) {
        upsertFromPrediction(r, null);
    }

    /** archiveJson 为 predictions/*.json 全文,与摘要行同写同存;传 null 时保留已有行归档。 */
    public void upsertFromPrediction(EngineModels.PredictionRecord r, String archiveJson) {
        try {
            EnginePredictionEntity row = queryByKey(r.getProjectId(), r.getId());
            long ts;
            if (row == null || row.getCreateTime() == null) {
                ts = r.getCreatedAt() != null ? r.getCreatedAt() : System.currentTimeMillis();
                while (tsTaken(ts)) ts++;
                row = new EnginePredictionEntity();
                row.setOwner(AuthUtil.getCurrentUsername());
            } else {
                ts = row.getCreateTime();
            }
            String archive = (archiveJson != null && !archiveJson.isEmpty())
                    ? archiveJson : row.getArchiveJson();
            row.setId(ts).setCreateTime(ts)
                    .setProjectId(r.getProjectId()).setRecId(r.getId()).setModelAssetId(r.getModelAssetId())
                    .setModelName(r.getModelName()).setRunId(r.getRunId()).setStatus(r.getStatus())
                    .setMessage(r.getMessage())
                    .setConditionCount(r.getConditions() == null ? 0 : r.getConditions().size())
                    .setUqRecordId(r.getUqRecordId())
                    .setFinishedTime(r.getFinishedAt())
                    .setArchiveJson(archive);
            iginxClient.getWriteClient().writeMeasurement(row);
        } catch (Exception e) {
            log.warn("预测记录清单同步失败: rec={} status={}", r.getId(), r.getStatus(), e);
        }
    }

    /** 读取预测记录 JSON 全文备份(本地 predictions/*.json 丢失时由 EngineProjectStore 恢复)。 */
    public String queryArchiveJson(String projectId, String recId) {
        EnginePredictionEntity row = queryByKey(projectId, recId);
        return row == null ? null : row.getArchiveJson();
    }
}
