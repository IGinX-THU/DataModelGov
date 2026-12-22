# DataModelGov 开发说明

## 需求与设计依据

功能、界面、交互、业务逻辑的设计**一律以交付文档为准**：
`datamodelgov-server/src/main/resources/matlab/delivery/docs/`
（完整界面设计说明书.docx、程序调用与独立使用手册.docx、界面页面与操作流程关联图.html、
程序与界面功能关联图.html、modules/{TC24,TC27,StartStop,F3,Stage4,UI} 下各 CSV 字典）。
本文件只涵盖构建与 MATLAB 集成，不是功能设计依据。

> 内置交付树固定放在 `src/main/resources/matlab/delivery/`（版本无关的固定目录名，
> 当前为 R065）。升级 MATLAB 程序版本时，把新交付包 `程序/` 的内层内容
> （advanced_C、docs、examples、manifests、programs、tools）整树覆盖该目录即可，代码零改动。
> 也可通过 `matlab.r06.root` 指向外部原始交付包（自动扫描定位，见 application.yml 注释）。

## 构建 / 运行

```powershell
mvn -o -pl datamodelgov-core -am compile -DskipTests   # 快速编译核心模块
mvn -o package -DskipTests                             # 打包（server 模块产出可执行 jar）
# ⚠️ 打包必须带 -am（或先 mvn install core）：core pom 的 matlab-engine systemPath 用 ${project.basedir} 相对路径，
#    无 -am 时 Maven 从 ~/.m2 读 core pom 会判 invalid，core 全部传递依赖（POI 等 ~40 个 jar）静默丢失，
#    目标机表现为 NoClassDefFoundError: org/apache/poi/ss/usermodel/Sheet。
#    正确命令: mvn -o -pl datamodelgov-server -am package -DskipTests```

- JDK 8（`java.version=1.8`），Maven 3.9。
- 源码文件必须是**不带 BOM 的 UTF-8**，否则 javac 报 `非法字符: '\ufeff'`。

## MATLAB 集成（program-run 仿真）

仿真通过 **MATLAB Engine API for Java**（`com.mathworks.engine.MatlabEngine`）执行：
`ProgramService.doRun` → `MatlabSimulationRunner`（`com.tsinghua.matlab`，非 Spring bean，
每个仿真任务 new 一个，持有引擎会话，用完 `close()`）。

- 编译期依赖 `datamodelgov-core/src/main/resources/libs/engine.jar`（直接从
  `<MATLAB>/extern/engines/java/jar/engine.jar` 拷来，保留原文件名，随项目提供，构建机不装 MATLAB 也能编译）。
  该目录已在 core 的 `<resources>` 中 `exclude`，避免被当作资源重复打进 classes。
  换 MATLAB 版本时只需用新版本的 `engine.jar` 覆盖该文件即可，`pom.xml` 里的 `systemPath` 不用改。
  打包后该 jar 位于 `datamodelgov-server-1.0.0-standalone.zip` 解压目录的 `lib/` 下，
  部署换版本时直接替换 `lib/engine.jar` 即可。
  `spring-boot-maven-plugin` 已开启 `includeSystemScope`，打包会带上该 jar。
- **运行期原生库加载**：服务启动后由 `MatlabNativeLibrary.prepare(...)` 用 JNA 调用
  Win32 `SetDllDirectory` / `SetEnvironmentVariable`，把 `<MATLAB>/bin/win64` 注入到
  本进程的 DLL 搜索路径与 `PATH`，并反射重置 `java.library.path` 缓存，
  随后自行 `System.loadLibrary("nativemvm")` 验证。**通常无需再手动改 PATH**。
  MATLAB 安装目录解析顺序：`matlab.engine.home`（application.yml）→ `MATLAB_ROOT` 环境变量
  → `PATH` 中的 `matlab.exe` 所在目录 → `C:\Program Files\MATLAB` 下最新版本。
  若探测失败（未装 MATLAB / 版本不匹配 / DLL 残缺），引擎不可用，
  仿真任务直接标记 FAILED，不会弹 Swing 对话框。
- application.yml 关键项：
  - `matlab.engine.enabled`（默认 true）置 false 可禁用引擎（任务直接 FAILED）；
  - `matlab.engine.home`（默认空）显式指定 MATLAB 安装根目录，避免自动探测选错版本。
- `MatlabSimulationRunner.isApiAvailable()` 用 `Class.forName(name, false, loader)`
  **不初始化** `MatlabEngine` 类——R2019b 的 `MvmImpl.<clinit>` 在原生库加载失败时会
  弹 Swing 对话框，在 headless Spring Boot 进程里会抛 `HeadlessException` 刷屏。
  真正的引擎启动放到 worker 线程的 `startMatlab()`，失败由 `run()` 抛出，任务 FAILED。
- `MatlabNativeLibrary` 不再自行 `System.loadLibrary("nativemvm")` 做探路——加载
  nativemvm.dll 会触发 `MatlabExecutor.<clinit>` → `MvmImpl.loadLibrary`，后者在依赖库
  缺失时通过 `SwingUtilities.invokeLater` 弹 Swing 对话框。改为只检查文件存在性 +
  注入路径。`startEngine()` 调用 `installHeadlessSuppressor()` push 一个自定义
  `EventQueue`，在 `dispatchEvent` 中静默吞掉 `HeadlessException`，然后再调
  `startMatlab()`。如果 `startMatlab()` 仍然失败（`UnsatisfiedLinkError` /
  `ExceptionInInitializerError`），`ProgramService` 捕获后标记 FAILED，不再回退。

```powershell
# 通常直接启动即可（原生库路径由服务自行注入）：
java -jar datamodelgov-server\target\datamodelgov-server-1.0.0.jar
# 若自动探测失败，可在 yml 里设 matlab.engine.home，或手动注入 PATH：
$env:PATH = "C:\Program Files\MATLAB\R2019b\bin\win64;" + $env:PATH
java -jar datamodelgov-server\target\datamodelgov-server-1.0.0.jar
```

### 关键实现要点（R2019b 实测）

- `set_param(model,'SimulationCommand','start')` 是**异步**的：命令返回时仿真已在后台运行，
  期间（编译+初始化，本机约 1-2 分钟）引擎调用会排队。
- 运行中取数：`set_param(model,'SimulationCommand','WriteDataLogs')` 把 `logsout` 刷进
  base workspace，再按游标取增量（运行中、暂停中都可用）。
- 真实暂停/恢复/停止：`SimulationCommand` 的 `pause` / `continue` / `stop`，
  暂停时 `get_param(model,'SimulationTime')` 冻结。
- 信号必须按 **BlockPath** 匹配 `logsout` 元素；只设 `DataLoggingName` 时按名字
  `getElement('Np')` 找不到（需要同时设 `DataLoggingNameMode='Custom'`）。
- 停止时间会对齐到固定步长的整数倍（`SimTimeUtil.alignToStep`），
  否则 Simulink 实际停在最近的步长边界，与界面显示对不上。
- 模型 `FixedStep` 常是表达式（如 `Ts`），需在 base workspace 里求值后才能拿到数值。

回退方案 `writeWrapper` + `progressiveReveal`（matlab -batch 跑完再回放）已移除。
引擎不可用时任务直接标记 FAILED，不再降级运行。

## 仿真程序配置框架（ProgramConfig）

仿真程序的"怎么跑、怎么采信号、页面怎么显示"全部由 `ProgramConfig`
（`com.tsinghua.program.config.ProgramConfig`）描述，存于 `ProgramEntity.configJson`。

- 配置编辑：程序管理页"配置"按钮 → `GET/PUT /program/config`，可视化编辑 + JSON 上传下载。
- 运行时：`ProgramService.doRun` 解析配置 → `writeProgramConfig` 把 `setupScript` 内容写到
  `taskDir/dmg_setup.m` → `MatlabSimulationRunner` 按配置写参数、cd(taskDir)、调用 `dmg_setup`（须在
  base workspace 留下 `dmg_cols`）→ runner 读 `dmg_cols` 构造 CSV 表头。
- 参数：前端按 `parameters[]` 动态渲染表单，提交时除固定项（name/version/stopTime/
  fixedStep/modelFile/projectName）外全部作为动态参数透传，runner 按 `matlabVar` 写入
  base workspace。
- 信号采集：`setupScript` 存的是 MATLAB 源码内容（不是文件名），运行时写入 taskDir；
  `signals[]` 字段用于文档化/probe 草稿，runner 当前不直接消费。
- AFO 回归基线：`program-config-afo.json`（含完整的 `dmg_setup` 脚本内容）。
- 源码参考：`program-templates/dmg_setup_afo.m`（与配置 JSON 中内联的脚本内容一致）。
- `ProgramConfigMapper.parse/stringify/validate` 前后端共用校验。

## 前端插件/扩展系统

当标准 `ProgramConfig.ui` 不够用时，集成人员可上传可复用的前端插件（JS/CSS），
程序配置通过 `ui.extension` 引用。

- 后端：`PluginController`（`/api/program/plugin`）+ `PluginService`，文件存储在
  `${data.dir}/extensions/<pluginId>/`，元数据索引在 `extensions/index.json`。
- 前端管理：程序菜单 → 插件管理（`plugin-management` 组件），支持上传/编辑/删除。
  删除前检查引用计数（扫描所有 `ProgramConfig.ui.extension.entry`）。
- 运行时加载：`program-run.js` 的 `loadExtension(ext)` 按 `ext.mode` 挂载：
  - `slot`：挂到 `data-plugin-slot` 锚点或 chart-grid 之后（增量）。
  - `override`：隐藏 `main` 区域，插件接管整个运行区。
- 插件契约：ES module，`export default` 类或工厂函数，接收 `ctx`：
  - `ctx.mount` / `ctx.shadow`：Shadow DOM 隔离的挂载点。
  - `ctx.config` / `ctx.signals`：ProgramConfig 与信号元数据。
  - `ctx.getData()`：最新 CSV 数据（headers + rows）。
  - `ctx.onData(fn)`：订阅实时数据流（SSE 推送时回调）。
  - `ctx.controls.start()/pause()/resume()/stop()`：仿真控制。
  - `ctx.getStatus()`：当前仿真状态。
  - `ctx.echarts`：共享 ECharts 实例。
  - 可选 `async init(ctx)` / `destroy()`。
- 错误边界：插件加载/运行异常不破坏主页面，只在 footer 提示。
- 认证：插件 JS/CSS 通过 `?token=<jwt>` query 参数认证（`import()` 不支持自定义 header）。
- 示例插件：`program-templates/afo-extra.js`（实时扭矩监控面板）。

## DataModelGov-cpp 原生引擎对接

- develop 分支新增 `com.tsinghua.dmgcpp`：`DmgCppProperties` / `DmgCppClient` /
  `DmgCppServerManager` / `DmgCppStatusMapper`。`engine.mode=cpp` 时优先走
  `dmg-server`（127.0.0.1:18080），未部署或健康检查失败自动回退 MATLAB 路径。
- 不改变 Controller、前端与文件契约：AFO 仍读写 `outputDir/{status,channels}.json`、
  `inbox/*.json`、`stream/*.json`；全模式仍读写 `adapter/status.json` 与 `inbox/*.json`。
- Service 分流点：`AfoService.prepare/run/save/close`、`TestbenchService.fullmode*`
  与 `runTask`（F-09/F-10 走 `/v1/tasks`）；C++ 会话由 worker 自行推进，Java 侧只同步状态。
- 建模类页面（`Tc24Service` / `F3FlightService`，F-01~F-08）统一经
  `ModelingRunnerFactory`：C++ 可用时走 `DmgCppModelingRunner` → `/v1/tasks`，
  否则回退 `MatlabFunctionRunner`。`runtimeDirectory` 从 config 的 `programRoot`/路径
  回溯到含 `Turboshaft-TS.mdl` 的程序目录，`gtessLibraryPath` 由 `DmgCppServerManager` 解析。
- C++ 结果统一落在 `<workDir>/adapter/task-result.json`，再拷回 Java 适配器约定的
  `resultFile`（`result.json` / `uq-result.json` / `prep-result.json` 等），前端零改动。
- 零 MATLAB 补齐（2026-12-21）：
  - TC24 安全停止：C++ 模式直写 `{outputDirectory}/run_control/stop_request.json`
    （RunControl 契约），不再借道 `dmg_tc24_stop` M 适配器；MATLAB 模式保持原路径。
  - F-09 设计点 commit：`designPointCommit` 在 C++ 会话走 `/v1/tasks`（feature=F-09-3, action=commit）。
  - F-11 快照恢复：C++ 会话快照为 `fullmode_snapshot.json(+.bin)`，Java 下发 inbox
    `restore` 命令（worker 先 close 再 restore，支持 `locationOverride` 重定位
    runtimeDirectory/gtessLibraryPath），轮询 processed_commands 回执与 status.json 到 paused；
    MATLAB 快照（snapshot.mat）仍走 MATLAB 引擎，二者互不兼容并给出明确报错。
  - 工作台引擎状态栏：`engine.mode=cpp` 时显示 `[C++] 原生引擎(dmg-server)已就绪/未就绪`，
    不再误报 MATLAB 引擎模式未启用。
- 本地 Excel 明细回读（`dmg_f34_d_read` / `dmg_tc24_read` / `dmg_tc27_read`）仍走 MATLAB；
  C++ 任务自身会产出 UQ/明细交付文件，Java 读回器按交付格式读取。
- 程序路径配置化（同 MATLAB 的 matlab.r06.root 语义）：`cpp.program-root` 配置
  programs 层（含 m_program_adaptive_tune/AFO_V_2/C_runtime），相对/绝对路径、配置到
  交付树根或程序层均可（自动向下最多3层定位）。解析顺序：program-root → matlab.r06.root
  交付树 programs 层（一份配置两引擎共用）→ 项目自包含副本（<workdir>/programs）兜底。
  接入点：`DmgCppServerManager.programsDir()/programDir(sub)`、`DmgCppModelingRunner`
  runtimeDirectory、`TestbenchService.cppProgramSource`（F-09/F-10/F-11）、
  `AfoService.runPrepareCpp`（AFO_V_2 + 通道CSV）。
- UQ 结果明细零 MATLAB 回读：TC27 交付走新增 `Tc27DeliveryDetailReader`（Java POI 直读
  ParameterDictionary/PosteriorSamples/Manifest，产出与 dmg_tc27_read.m 同构 parameterTable，
  失败回退 MATLAB）；TC24 C++ UQ 交付（posterior_*.xlsx）直接复用 C++ 任务写出的
  `<runId>_dmg_uq_detail.json`；F3 系列维持 `F3DeliveryDetailReader` POI 优先。
  辨识明细 result_view.mat 为 MATLAB 专属产物，C++ 运行的辨识明细来自 task-result.json。
- 建模任务超时：`cpp.task-timeout-ms`（默认 6 小时，覆盖飞参整批/自演化）。
- 部署包双平台布局：`DataModelGov-cpp/bin/linux/{dmg-server,dmg-worker,libgtess_*.so}`
  与 `DataModelGov-cpp/bin/windows/{dmg-server.exe,dmg-worker.exe,gtess_*.dll}`
  （Linux 产物来自 `DataModelGov-cpp/build`，Windows 产物约定放 `DataModelGov-cpp/build-win`，
  未编译的平台打包时自动跳过）。Java 按运行平台自动选择：`DmgCppServerManager.binDir()`
  先找 `bin/<linux|windows>`，回退扁平 `bin/` 与开发态 `build/bin`；可执行名 Windows 补
  `.exe`，gtess 库按平台找 `libgtess_*.so` / `gtess_*.dll`。`engine.mode`（matlab | cpp）
  是唯一引擎开关（cpp=C++ 优先回退 MATLAB，matlab=全 MATLAB），与平台无关。
  配置段命名：C++ 引擎为 `cpp.*`（与 `matlab.*` 对应），engine 下仅保留 `mode` 公共开关，
  MATLAB 专属的 r06.root/afo.* 已并入 `matlab.*`。
  `bin/start.sh` 兜底 chmod（含子目录），`stop.sh`/`stop.bat` 兜底停止 dmg-server
  （stop.bat 用 `taskkill /f` 强杀 Java 不走 @PreDestroy，必须兜底杀 dmg-server.exe）。
- 单引擎语义（2026-12-21 起）：`engine.mode` 决定唯一执行后端，**无回退机制**——
  cpp 模式下 dmg-server 未就绪直接报错（提示查看 DataModelGov-cpp/logs/dmg-server.log），
  绝不静默回退 MATLAB；matlab 模式下不使用 C++。MATLAB 引擎池/AFO 专属引擎预热仅
  在 matlab 模式进行；cpp 模式对应预热为 DmgCppServerManager 就绪后异步走一次
  /v1/catalog（验证 dmg-server→dmg-worker 链路 + 预热页缓存）。
  `matlab.engine.enabled` 配置已移除（语义并入 engine.mode）。
- Linux 产物必须低 glibc 兼容构建：直接在 ubuntu:24.04 构建（Dockerfile）会要求
  GLIBC_2.33/2.34/2.38，麒麟V10 SP1(glibc 2.28) 上秒退。正确做法：
  `docker run --rm -v "$(pwd)":/repo -w /repo/DataModelGov-cpp ubuntu:18.04 bash scripts/build-docker-kylin.sh`
  产出 build-kylin/bin（server/worker 静态链接 libstdc++/libgcc），
  distribution.xml 的 Linux fileSet 指向 build-kylin/bin。
  无 Docker 时可用 zig 交叉编译（本机已验证，产物 GLIBC≤2.17、零 GLIBCXX 依赖）：
  1) zig 0.13 Windows 版解压至 /tmp/zigtool，`DataModelGov-cpp/cmake/toolchain-zig-kylin.cmake`
     已配置 cc/c++/ar 包装（`-target x86_64-linux-gnu.2.27`）；
  2) `cmake -S DataModelGov-cpp -B DataModelGov-cpp/build-kylin -G "MinGW Makefiles"
     -DCMAKE_MAKE_PROGRAM=<mingw32-make> -DCMAKE_TOOLCHAIN_FILE=cmake/toolchain-zig-kylin.cmake
     -DCMAKE_BUILD_TYPE=Release -DDMG_BUILD_TESTS=OFF`
  3) `cmake --build DataModelGov-cpp/build-kylin`。
  注意：server main.cpp 的错误信息拼接在 #else 分支不能留空（clang 对空参数列表报错）。
- dmg-server 已移植为双平台：`src/server/main.cpp` 顶部平台适配层——Windows 用 winsock2
  （WSAStartup/closesocket/SO_RCVTIMEO 毫秒）+ `CreateProcess`（日志句柄继承重定向替代
  fork+freopen）+ `WaitForSingleObject/GetExitCodeProcess`（替代 waitpid WNOHANG）+
  `GetModuleFileNameA`（替代 /proc/self/exe）+ `_popen`（catalog 代理）+
  SetConsoleCtrlHandler（Ctrl+C/关窗优雅退出）+ 监听 socket 去 inherit 防泄漏；
  HTTP 路由、任务文件契约、SSE 流、RunControl 停止文件语义与 Linux 版完全一致。
  `src/server/CMakeLists.txt` 增加 WIN32 分支（链接 ws2_32）。worker/core 层原有 `_WIN32`
  分支，Windows 构建输出约定为 `DataModelGov-cpp/build-win`。
- GTESS 动态库路径：`cpp.gtess-main-library` / `gtess-afo-library` 留空时按
  `<部署根>/DataModelGov-cpp/bin/<平台>/` → `build/bin/` 顺序解析。

## IginX 关系表与文件档案约定（2026-12-22 起）

- **写入即备份**：入 IginX 关系表时，同时把对应 JSON 档案全文写进该行的
  `archiveJson` 字段；与本地文件**一次序列化、同写同存**，两处内容完全一致。
- **查询直接读字段**：清单/详情/比较/预测等查询优先用关系表行（含 `archiveJson`）
  组装结果，**不再回读本地文件**；仅在归档行缺失（旧部署/回填未完成）或 IginX 故障时
  才回退文件，且回填缺行时也要带上全文。
- 已有实现：`EngineTaskRecordEntity.archiveJson`（task.json）、
  `EngineModelAssetEntity.archiveJson`（models/*.json）、
  `EngineUqRecordEntity.archiveJson`（uq/*.json）、
  `EnginePredictionEntity.archiveJson`（predictions/*.json）、
  `EngineTestbenchEntity.archiveJson`（testbench-sessions/*.json，含 fullmode 会话）、
  `EngineAfoSessionEntity.archiveJson`（afo/{runId}.json）；
  `EngineProjectStore.saveTask/saveModel/saveUqRecord/savePrediction` 与
  `TestbenchService.writeTaskIndex/writeFullmodeIndex`、`AfoService.writeSessionIndex`
  一次序列化同时落盘与入表；各 `upsert*(..., archiveJson)` 传 null 时保留已有归档，
  避免阶段行覆写清掉全文；`getTask/getUqRecord`、`TestbenchService.requireTask`
  本地档案缺失时从 IginX 行恢复原路径；`/models` 全量接口由 `listModelsFromArchive`
  从归档还原；清单回填（backfillModels/UqRecords/Predictions/Records/Sessions）
  均为差集补齐且带全文。
- C++/MATLAB 合同分流（2026-12-22 复核）：`ModelingRunnerFactory` 在 cpp 模式遇
  `dmg_*_read`/`dmg_tc24_stop` 直接报错（明细走 Java POI 直读/C++ 明细JSON，
  停止走 run_control 直写，绝不触碰 MATLAB 池）；`taskExec`/`commitDesignPoint`
  按 `r.cpp || isCppEngine()` 分流（防服务重启后恢复态丢 cpp 标志）；
  F3 自演化 UQ 的 `readresult`、稳态飞参 UQ 的 `uqstatus` 在 cpp 模式跳过
  （C++ F-06 无这两个动作，误调会落进默认编排真跑辨识）。
- 前端左下角引擎标识按 `engine-status` 的 `mode`（`engine.mode=cpp|matlab`）显示，
  不写死 "MATLAB R2019b"。
- 辨识页状态同步：SSE 之外保留 5s `/status` 兜底轮询（仅运行态发请求），
  避免后端已完成而前端永远停在"辨识运行中"。
