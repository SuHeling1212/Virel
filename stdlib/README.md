# Virel 标准库与运行时

启动器按源码内容构建，宿主 Java 只参与编译。math.vir 和 array.vir 随编译器打包，链接时按引用加载。arm64 下是用具名指令生成裸机例程的 Java 源码。它们与用户可调用的 Virel 源码分层维护。目标程序不需要 JVM。

| 来源 | 职责 | 不应承担的职责 |
| --- | --- | --- |
| math.vir | gcd、lcm、sum、floor、ceil、round、pow、abs、min、max、exp、ln、sqrt、三角函数和常量 | 宿主数学调用 |
| array.vir | indexOf、contains 的泛型搜索与相等比较 | 指针地址比较 |
| arm64/LibArraySearch.java | O2 和 O3 连续存储扫描，O0 和 O1 对照源码 | 改变查找语义 |
| arm64/LibSignatures.java | 内建函数签名和能力名称，供模块解析、影响分析和代码生成共用 | 算法实现 |
| arm64/LibNumbers.java | 整数、分数、进位、精确除法与余数 | 将用户数值截断到一个寄存器 |
| arm64/LibHeap.java | 堆内分配、标记、回收和空闲块合并 | 系统物理页分配、进程隔离 |
| arm64/LibCollections.java | 数组、Map、值复制、键查找和比较 | 全局对象目录 |
| arm64/LibObjects.java | 对象打印、异常展开、失效检查 | 身份授权 |
| arm64/LibStrings.java、LibText.java | Unicode 标量串、拼接、编码、大小写 | 终端驱动 |
| arm64/LibCore.java | 核心转换、解析、数组算法与回调 | 任务管理 |
| arm64/LibDevices.java | MemoryRegion 和硬件能力访问 | 设备分配策略 |
| arm64/LibConsole.java | 字符输入输出、数字格式化、裸机 UART 与用户态 SVC 出口 | 登录、会话管理和调度 |

以前 math 函数被装进 Java 文本块，返回、屏障、读计数器和 UART 等待等指令则直接用十六进制机器字写在算法中。这样可以跳过外部汇编器，但库算法和编码混在一起。现在库通过目标适配器发出指令。十六进制数值掩码与 Unicode 常量仍是数据。指令位域编码保留在后端。

src/ 下的 VirtBoard、Pages、TimerIRQ、UserContext、NativeObject 和 MMU 启动代码属于板级支持、演示和链接设施。它们不属于可移植标准库。现有接口保持兼容，未把演示的任务切换当作系统调度器。
