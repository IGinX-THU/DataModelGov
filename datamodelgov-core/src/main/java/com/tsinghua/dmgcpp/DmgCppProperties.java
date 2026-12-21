package com.tsinghua.dmgcpp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** DataModelGov-cpp 引擎对接配置（application.yml 的 cpp.* 段，与 matlab.* 对应）。 */
@Component
public class DmgCppProperties {

    /** 引擎唯一开关：engine.mode = matlab | cpp（默认 cpp，目标机零 MATLAB）。 */
    @Value("${engine.mode:cpp}")
    private String engineMode;

    @Value("${cpp.base-url:http://127.0.0.1:18080}")
    private String baseUrl;

    @Value("${cpp.home:}")
    private String home;

    @Value("${cpp.start-timeout-sec:15}")
    private int startTimeoutSec;

    @Value("${cpp.gtess-main-library:}")
    private String gtessMainLibrary;

    @Value("${cpp.gtess-afo-library:}")
    private String gtessAfoLibrary;

    /** C++ 引擎程序根目录(programs 层,含 m_program_adaptive_tune/AFO_V_2 等)。
     *  语义同 matlab.r06.root:相对/绝对磁盘路径,配置到交付树根/程序层均自动向下扫描定位;
     *  留空回退 matlab.r06.root 配置的交付树(MATLAB 同源配置),再留空才按项目自包含副本兜底。 */
    @Value("${cpp.program-root:}")
    private String programRoot;

    /** 建模类任务最长等待时间（毫秒）：飞参整批/自演化允许较长执行。 */
    @Value("${cpp.task-timeout-ms:21600000}")
    private long taskTimeoutMs;

    public boolean isEnabled() {
        return engineMode != null && "cpp".equalsIgnoreCase(engineMode.trim());
    }

    public String getEngineMode() {
        return engineMode == null || engineMode.trim().isEmpty() ? "matlab" : engineMode.trim();
    }

    public String getBaseUrl() {
        return baseUrl == null || baseUrl.trim().isEmpty() ? "http://127.0.0.1:18080" : baseUrl.trim();
    }

    public String getHome() {
        return home == null ? "" : home.trim();
    }

    public int getStartTimeoutSec() {
        return startTimeoutSec <= 0 ? 15 : startTimeoutSec;
    }

    public String getGtessMainLibrary() {
        return gtessMainLibrary == null ? "" : gtessMainLibrary.trim();
    }

    public String getGtessAfoLibrary() {
        return gtessAfoLibrary == null ? "" : gtessAfoLibrary.trim();
    }

    public String getProgramRoot() {
        return programRoot == null ? "" : programRoot.trim();
    }

    public long getTaskTimeoutMs() {
        return taskTimeoutMs <= 0 ? 21600000L : taskTimeoutMs;
    }
}
