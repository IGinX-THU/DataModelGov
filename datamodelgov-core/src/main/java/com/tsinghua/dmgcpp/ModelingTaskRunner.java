package com.tsinghua.dmgcpp;

/** 建模类任务的统一执行句柄：MATLAB 与 dmg-cpp 两条路径共用。 */
public interface ModelingTaskRunner {

    /** 执行任务并返回适配器原始返回值（通常是 JSON 文本或 "ok"）。 */
    Object run() throws Exception;

    /** 协作取消请求；不支持真正中断时由调用方按检查点处理。 */
    void requestCancel();
}
