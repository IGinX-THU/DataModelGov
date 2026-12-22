package com.tsinghua.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tsinghua.auth.util.AuthUtil;
import com.tsinghua.entity.EngineModelAssetEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 模型成果清单服务(EngineProjectStore.saveModel 挂钩同步;清单分页查询)。 */
@Slf4j
@Service
public class EngineModelRecordService extends IginxListService<EngineModelAssetEntity> {

    @Override
    protected String prefix() { return "relational_system.engine_model_assets"; }

    @Override
    protected Class<EngineModelAssetEntity> type() { return EngineModelAssetEntity.class; }

    @Override
    protected String idColumn() { return "modelId"; }

    @Override
    protected Long rowKeyOf(EngineModelAssetEntity row) { return row.getCreateTime(); }

    /** 模型登记/更新后同步清单行(无全文时保留已有归档)。 */
    public void upsertFromModel(EngineModels.ModelAsset m) {
        upsertFromModel(m, null);
    }

    /** 模型登记/更新后同步清单行(新模型建行,已有按 modelId 覆写)。
     *  archiveJson 为 models/*.json 全文,与摘要行同写同存;传 null 时保留已有行归档,
     *  避免阶段行覆写把已备份的全文清掉。查询时直接读该字段,不再回读文件。 */
    public void upsertFromModel(EngineModels.ModelAsset m, String archiveJson) {
        try {
            EngineModelAssetEntity row = queryByKey(m.getProjectId(), m.getId());
            long ts;
            if (row == null || row.getCreateTime() == null) {
                ts = m.getCreatedAt() != null ? m.getCreatedAt() : System.currentTimeMillis();
                while (tsTaken(ts)) ts++;
                row = new EngineModelAssetEntity();
                row.setOwner(AuthUtil.getCurrentUsername());
            } else {
                ts = row.getCreateTime();
            }
            String archive = (archiveJson != null && !archiveJson.isEmpty())
                    ? archiveJson : row.getArchiveJson();
            row.setId(ts).setCreateTime(ts)
                    .setProjectId(m.getProjectId()).setModelId(m.getId()).setTaskId(m.getTaskId())
                    .setName(m.getName()).setSourceBusiness(m.getSourceBusiness()).setStage(m.getStage())
                    .setRoute(m.getRoute()).setResultStatus(m.getResultStatus()).setEngineId(m.getEngineId())
                    .setParentModelId(m.getParentModelId())
                    .setUqCount(m.getUqRecordIds() == null ? 0 : m.getUqRecordIds().size())
                    .setDeliveryFile(m.getDeliveryWorkbookFile())
                    .setArchiveJson(archive);
            iginxClient.getWriteClient().writeMeasurement(row);
        } catch (Exception e) {
            log.warn("模型成果清单同步失败: model={} status={}", m.getId(), m.getResultStatus(), e);
        }
    }

    /** 从关系表 archiveJson 还原完整模型成果(按登记时间倒序);查询不再回读 models/*.json。
     *  返回空表示该表尚无归档行(旧部署/回填未完成),调用方再回退文件读取。 */
    public List<EngineModels.ModelAsset> listModelsFromArchive(String projectId) {
        List<EngineModels.ModelAsset> out = new ArrayList<>();
        ObjectMapper om = new ObjectMapper();
        for (EngineModelAssetEntity row : queryAll(projectId)) {
            if (row.getArchiveJson() == null || row.getArchiveJson().trim().isEmpty()) continue;
            try {
                EngineModels.ModelAsset m = om.readValue(row.getArchiveJson(), EngineModels.ModelAsset.class);
                if (m.getId() != null) out.add(m);
            } catch (Exception e) {
                log.warn("模型成果归档反序列化失败: model={}", row.getModelId(), e);
            }
        }
        out.sort(Comparator.comparing(EngineModels.ModelAsset::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /** 读取单份模型成果的 JSON 全文备份(本地档案缺失时可据此恢复)。 */
    public String queryArchiveJson(String projectId, String modelId) {
        EngineModelAssetEntity row = queryByKey(projectId, modelId);
        return row == null ? null : row.getArchiveJson();
    }
}
