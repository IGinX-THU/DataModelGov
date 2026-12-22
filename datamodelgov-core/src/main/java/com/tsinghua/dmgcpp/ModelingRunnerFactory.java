package com.tsinghua.dmgcpp;

import com.tsinghua.matlab.MatlabEnginePool;
import com.tsinghua.matlab.MatlabFunctionRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 建模类任务执行器工厂：单引擎语义，无回退——
 * engine.mode=cpp 时只走 dmg-cpp（不可用直接报错，绝不回退 MATLAB，避免静默走错引擎）；
 * engine.mode=matlab 时只走 MATLAB 池。LOCAL_ONLY(结果回读/停止适配器)是 MATLAB 专属,
 * cpp 模式下直接报错(明细走 Java POI 直读/C++ 明细JSON,停止走 run_control 直写)。
 */
@Component
public class ModelingRunnerFactory {

    /** 这些入口是 Java 侧本地后处理/停止请求，C++ worker 无对应动作，继续走 MATLAB。 */
    private static final Set<String> LOCAL_ONLY = new HashSet<>(Arrays.asList(
            "dmg_f34_d_read", "dmg_tc24_read", "dmg_tc27_read", "dmg_tc24_stop"));

    @Autowired
    private DmgCppServerManager manager;

    @Autowired
    private DmgCppClient client;

    @Autowired
    private DmgCppProperties properties;

    /** dmg-cpp 引擎当前是否可用（零 MATLAB 目标机的分流判断入口）。 */
    public boolean cppActive() {
        return manager.isAvailable();
    }

    public ModelingTaskRunner create(File adapterDir, String function, Object[] args, File logFile,
                                     MatlabEnginePool enginePool,
                                     MatlabFunctionRunner.ProgressCancellationSink sink) throws IOException {
        boolean cppMode = properties.isEnabled();
        if (cppMode) {
            // 回读/停止适配器(dmg_*_read/dmg_tc24_stop)是 MATLAB 专属:
            // cpp 模式下明细由 Java POI 直读或 C++ 结构化明细JSON兜底,安全停止由 run_control 直写。
            // 绝不能"维持原路径"去碰 MATLAB 池——那会报"MATLAB 引擎池不可用",误导排障方向。
            if (LOCAL_ONLY.contains(function)) {
                throw new IOException("engine.mode=cpp 不支持 MATLAB 适配器 " + function
                        + ";明细回读应由 Java POI 直读或 C++ 结构化明细JSON兜底,"
                        + "安全停止由 run_control/stop_request.json 直写。"
                        + "若持续出现,请检查交付Excel格式是否被识别。");
            }
            if (!manager.isAvailable()) {
                throw new IOException("engine.mode=cpp 但 dmg-server 未就绪(不回退 MATLAB)；"
                        + "请检查 DataModelGov-cpp/logs/dmg-server.log 与 dmg-cpp 进程");
            }
            File configFile = args != null && args.length > 0 && args[0] instanceof String
                    ? new File((String) args[0]) : new File(adapterDir, "config.json");
            return new DmgCppModelingRunner(client, manager, properties, adapterDir, function,
                    configFile, logFile, sink);
        }
        return matlabRunner(adapterDir, function, args, logFile, enginePool, sink);
    }

    private ModelingTaskRunner matlabRunner(File adapterDir, String function, Object[] args, File logFile,
                                            MatlabEnginePool enginePool,
                                            MatlabFunctionRunner.ProgressCancellationSink sink) throws IOException {
        if (enginePool == null) {
            throw new IOException("MATLAB 引擎池不可用(engine.mode=" + properties.getEngineMode()
                    + " 模式下不预热；请切换 engine.mode=matlab)");
        }
        return new MatlabModelingRunner(new MatlabFunctionRunner(adapterDir, function, args,
                logFile, enginePool, sink));
    }

    private static final class MatlabModelingRunner implements ModelingTaskRunner {
        private final MatlabFunctionRunner delegate;

        private MatlabModelingRunner(MatlabFunctionRunner delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object run() throws Exception {
            return delegate.run();
        }

        @Override
        public void requestCancel() {
            delegate.requestCancel();
        }
    }
}
