# Virel · 维瑞尔

Virel 是一门实验性系统编程语言，源自 FCL 和 CilExec。它用统一的数值类型处理整数和分数，用对象封装内存与设备访问，并通过自研 ARM64 后端直接生成机器码。

**当前运行目标是 QEMU 的 ARM64 `virt` 裸机。** 编译器在宿主机上使用 JDK 21，生成的程序不依赖 JVM。Linux 和 macOS 原生用户态程序仍在规划中，当前的 ELF 不能直接用 `./hello` 运行。

[语言规范](docs/specification.zh-CN.md) · [标准库](stdlib/README.md) · [VS Code 扩展](extensions/vscode/README.md) · [持续集成](https://github.com/SuHeling1212/Virel/actions/workflows/native.yml)

## 运行第一个程序

准备 Git、POSIX shell 和包含 `jdk.compiler` 的 JDK 21。运行镜像还需要 `qemu-system-aarch64`。如果只想验证编译结果，可以先跳过 QEMU，使用下文的 Python 指令跟踪器。

```sh
git clone https://github.com/SuHeling1212/Virel.git
cd Virel
./virelc --self-test
mkdir -p build
```

将下面的代码保存为仓库根目录下的 `hello.vir`。顶层语句按顺序执行，无需声明入口函数。

```text
func square(x) {
    return x * x
}

io.println("Hello, Virel!")
io.println(square(10000000000))
io.println(1/3 + 1/6)
```

编译并启动虚拟机：

```sh
./virelc --target arm64-virt-runtime hello.vir -o build/hello.elf --opt-level 3
qemu-system-aarch64 -machine virt -cpu cortex-a57 -m 128M \
  -nodefaults -display none -serial mon:stdio -kernel build/hello.elf
```

串口应输出以下三行。程序结束后，按 `Ctrl+A`，松开后再按 `X` 退出 QEMU。

```text
Hello, Virel!
100000000000000000000
1/2
```

第一个计算结果超过了 64 位无符号整数的范围，第二个结果保留了精确分数。可以用仓库自带的指令跟踪器核对这三个输出：

```sh
python3 tests/check_elf.py build/hello.elf 'Hello, Virel!\n100000000000000000000\n1/2'
```

## 从一段代码看懂对象语义

```text
class Counter {
    private value = 0

    public func get() { return this.value }
    func increment() { this.value++ }
}

counter = new Counter()
view = counter.readOnly()
counter.increment()
io.println(view.get())    // 1

a = [1, 2, 3]
b = a
b[0] = 9
io.println(a[0])          // 1
io.println(b[0])          // 9
```

- **类实例有身份。** 同一实例的只读视图能看到最新状态。只读访问者可以调用显式声明为 `public` 的方法，未加修饰的方法需要写权限。`private` 成员的访问范围限于声明类内部。
- **数组和 Map 具有值语义。** 运行时可以共享底层存储，写入时仍须保留其他副本的值。容器中的类实例继续保持对象身份。
- **字符串按 Unicode 标量索引。** `#s` 返回标量数量，UTF-8 编码后的字节数可能不同。
- **硬件访问需要授权。** 例如读取通用计时器需要在编译时指定 `--allow-hardware counter`。参见[硬件测试程序](tests/fixtures/hardware/kernel.vir)。

## 使用编译器

| 命令或选项 | 用途 |
| --- | --- |
| `./virelc --tokens hello.vir` | 查看词法单元 |
| `./virelc --ast hello.vir` | 查看抽象语法树 |
| `./virelc --parse hello.vir` | 仅检查语法，完整类型检查需编译 |
| `--target arm64-virt-runtime` | 常用目标，包含精确数值、对象、集合和垃圾回收 |
| `--target arm64-virt` | 精简启动目标，仅支持有限的编译期求值和串口输出 |
| `--opt-level 0` 至 `3` | 选择优化等级，默认 2 |
| `--opt-budget 100000` | 限制可选优化分析的工作量 |
| `--heap-bytes 65536` | 设置运行时堆容量，单位为字节 |
| `--mmu on` | 启用裸机页表和内存保护 |

O3 可以调用 LLVM 的 `opt` 提议部分优化。Virel 验证候选结果，保留精确运算回退路径，自行完成寄存器分配和 ARM64 指令生成。可设置 `VIREL_LLVM_OPT=opt-19` 指定工具，或用 `VIREL_LLVM_OPT=off` 关闭这一步。

### VS Code

[扩展源码和安装说明](extensions/vscode/README.md)提供 `.vir` 高亮、代码片段、标准库补全和保存时语法检查。在受信任的工作区中，将用户设置 `virel.compilerPath` 指向 `virelc` 的绝对路径，即可从命令面板执行 `Virel: Build ARM64 ELF`。

## 验证与性能

在仓库根目录按需运行以下测试。完整依赖和执行顺序见 [CI 配置](.github/workflows/native.yml)。

| 命令 | 验证内容 |
| --- | --- |
| `./tests/runtime.sh` | 编译器自检、指令跟踪和错误输入 |
| `./tests/qemu.sh` | QEMU 启动及串口输出 |
| `VIREL_QEMU_MMU=on ./tests/qemu.sh` | 开启 MMU 后的内存保护、中断和任务隔离 |
| `VIREL_CLANG=clang-19 python3 tests/workloads.py` | 在同一 ARM64 虚拟机中对照 Virel 和 C |
| `python3 tests/host_bench.py` | 在宿主机上对照 C、Java 和 Python |

QEMU 测试记录模拟计时器的 ticks，宿主机测试记录纳秒。两组结果只能在各自表内比较，不能据此推算 Virel 相对 Java 或 Python 的真机速度。

## 继续阅读

- [语言规范](docs/specification.zh-CN.md)涵盖语法、类型和运行时行为，部分章节描述设计目标。
- [测试程序](tests/fixtures/)包含可编译的[模块](tests/fixtures/modules/kernel.vir)、[对象](tests/fixtures/objects/kernel.vir)和[任意精度数值](tests/fixtures/numbers/wide.vir)用例。
- [编译器源码](src/)与[标准库及运行时](stdlib/)分别维护编译流程和目标程序所需的实现。
- [开发路线](docs/roadmap.zh-CN.md) · [ARM64 性能记录](docs/performance-arm64.zh-CN.md) · [构建与供应链](docs/supply-chain.md)

### 独立 EL0 应用
`./virelc --target arm64-el0 app.vir -o app.bin` 生成供 VeyraOS 加载的平坦 AArch64 用户代码。入口虚拟地址 0x80000000，最大 2 MiB，使用 VeyraOS 动态堆 ABI，要求新版 VeyraOS。堆从 0xc0000000 开始，初始虚拟范围 2 MiB，SVC 4 的 x0=250、x1=所需 2 MiB 块数，按需扩展到当前板级地址布局的 1 GiB 边界。内核按首次访问提交 4 KiB 页。位图和标记栈分别从 0x100000000 和 0x102000000 开始，GC 仅清理实际用到的位图前缀。清扫通过 x0=251、x1=起点、x2=排他终点归还堆尾和内部空洞中的整页，保留空闲链表头和所有存活对象的地址。嵌入式 --task-a 保留固定堆。旧内核可在输出路径后加 --heap-mode fixed，生成兼容原固定堆布局的镜像。该命令不需要内核源码，也不链接本机库。

### 实验性 EL1 动态堆

`--kernel-heap on` 仅用于具有板级内核内存 ABI 的 `arm64-virt-runtime`，不能与 `--heap-bytes`、编译器内置 MMU 或嵌入式任务模式组合。必须链接 `native.kernelHeapGrow(oldEnd,wantedEnd)` 、`native.kernelHeapTrim(liveEnd,oldEnd)`、`native.kernelHeapEnsure(begin,end)` 和 `native.kernelHeapHole(begin,end)` 四个 unsigned 双参原始绑定；板级启动必须在首次分配前建立 EL1 专用虚拟区域。

运行时从空堆开始，先回收再按需提交，增长同时预留动态位图/标记工作区；尾部不再存活的整页在 GC 后归还板级物理池。内部分配空洞继续复用，尚不主动释放 EL1 空洞物理页。默认固定 EL1 堆和既有 EL0 ABI 不变。此选项供 VeyraOS 集成测试，完整的内核资源耗尽恢复仍需单独验收。

开启实验性的 `--kernel-heap on` 时，实际堆分配超出虚拟容量或板级物理提交失败会抛出 `"kernel heap exhausted"`。异常字符串在启动时准备，不依赖新的堆分配；已有 `try/catch` 可以捕获。数组越界、堆损坏等其他陷阱保持原行为；未捕获异常仍然中止。此机制不保证调用者已完成的业务修改自动回滚。

模块可以显式声明名为 `.` 的根节点类（`class . { ... }`），其他节点可通过 `extends .` 直接继承。支持 `new .(...)`、`null(.)`、`array.empty(.)`，真实类型名称为 `.`。普通未继承的 Virel 实现类仍可独立存在；不自动强行给所有语言类添加系统节点的身份与字段。

EL1 的空闲块现在可以释放内部完整物理页，保留首 24 字节头部和相邻存活对象所在页。重用空闲块之前调用板级事务性 ensure（包括新分割头部），失败时不修改原空闲链；可尝试其他空闲块。旧 EL0 堆策略不变。
