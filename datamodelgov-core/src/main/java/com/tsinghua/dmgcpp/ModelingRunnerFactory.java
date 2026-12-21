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
 * engine.mode=matlab 时只走 MATLAB 池。仅 LOCAL_ONLY 的 Java 本地后处理不受模式影响。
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
            if (LOCAL_ONLY.contains(function)) {
                // Java 本地后处理(结果明细回读/停止请求)，无引擎执行语义，维持原路径
                return matlabRunner(adapterDir, function, args, logFile, enginePool, sink);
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
