# Virel 语言规范 v0.1

状态：设计基线，分阶段实现。前身 FCL；源码 `.vir`；编译器 `virelc`；首目标 AArch64 裸机；原生机器码，无 JVM 或宿主 OS 运行依赖（第一代编译器自身使用 Java）。

## 原则

一切皆对象（语义抽象而非强制堆布局）；隐藏裸指针；默认内存安全；统一数值类型；自动类型、内存、存储宽度推导；在预算内进行静态化和影响范围分析。普通程序员描述计算，编译器决定实现。语言的安全与优化等级无关。保留受权硬件访问。最终自举并支持持久化执行。

## 词法、语句、作用域

UTF-8；`//` 和 `/* */`；换行或 `;` 分隔语句；支持顶层执行，无强制 main。标识符首字母/下划线后跟字母、数字、下划线（Unicode 可在后续扩展）。首次赋值定义变量，后续赋值修改绑定；读取未定义变量报错。`const` 禁止重新绑定。函数局部变量具有词法作用域；模块公开定义默认 public，private 限制定义边界。普通局部不导出。`namespace name { ... }`。`import "path.vir"` 导入公开定义，不执行顶层普通语句；`include` 导入并执行顶层语句。顶层初始化顺序和循环依赖检测必须确定。

```text
io.println("Hello World!")
a = 10
func add(a, b) { return a + b }
if (a > 0) { a-- }
while a > 0 { a-- }
```

`if`/`while` 条件圆括号可选；`else if`、`else`、`for (i = 0; i < n; i++)`、`for item in values`、`break`、`continue`。函数 `func`、`return`，按名称和参数数量重载，自动推导类型；函数值、调用特化。函数参数和返回不要求类型标注；必须保障语义正确性。`try { ... } catch error { ... }`、`throw` 为异常设计目标。

## 类型与算子

`number`、`boolean`、`string`、`array`、`map`、`object`、`function`、`null`。数值数学语义任意精度整数及精确有限十进制/有理数是目标；近似超越数有明确精度。`1 == 1.0`，`0.1 + 0.2 == 0.3`。自动选择机器表示；不能静默溢出。早期后端不支持的数值须明确拒绝或使用受检实现，不能假装完整精确数值系统。ABI 和硬件允许固定宽度表示能力，不作为普通数值类型。

算子 `+ - * / % ** ++ -- += -= *= /= %=`，`== != < <= > >=`，`and or not !` 短路逻辑，`& | ^ ~ << >>` 整数位运算（`^` 异或，`**` 幂），`#` 长度。普通语法无取址/解引用。求值次序须明确，优化保持副作用、异常和精度。数组零起始、有效边界检查，多维嵌套。数组和 Map 暂采值语义（可 COW，包含类实例仍为引用），字符串不可变 Unicode 码点索引。`link` 暂不列入核心语法。

## 对象

```text
class Counter {
    value = 0
    init(initial) { this.value = initial }
    func add() { this.value++ }
}
a = new Counter(10)
b = a
b.add()
io.println(a.value) // 11
```

类实例具有独立身份及共享引用；不同于 FCL 0.0.5 的深复制。`class`, `new`, `this`, `init`, `extends`, `super`；单继承、按参数数量重载/重写及动态分派，公开/私有成员。普通对象引用绝不暴露实际地址。对象打印真实公开字段、公开函数只显示名称；隐藏私有字段、方法体、地址；有深度/大小限制和循环引用检测，不能触发任意副作用。

```text
Counter {
    value: 11,
    func add
}
```

有独立生命周期的对象具有 `.destroy()`, `.exists()`, `.type()`；销毁使旧引用失效，后续非法访问拒绝。设备销毁注销软件对象，不销毁硬件；重新发现创建新身份。`Memory.destroy()` 移除；即时释放物理资源可延后至安全点。权限在系统资源操作时检查。默认内存安全，自动生命周期/逃逸分析、栈/堆/区域分配和必要回收；禁止普通裸指针及越界访问。

## 标准库规划

- 全局：`number`, `string`, `boolean`, `type`, `is`, `assert`。
- `math`: abs,min,max,floor,ceil,round,sqrt,pow,exp,ln,log,sin,cos,tan,asin,acos,atan,gcd,lcm,sum,pi,e。
- `array`: insert,remove,append,slice,concat,reverse,sort,contains,indexOf,fill,map,filter。
- `map`: get,put,remove,contains,keys,values,merge。
- `string`: length,slice,split,join,replace,contains,indexOf,trim,upper,lower,encode,decode。
- `Memory`: allocate(size[,alignment]),sizeOf,pageSize,map(resource,permissions)；区域对象 read/write/destroy。普通程序无需管理内存。无通用 copy()。
- `io`: print,println,readLine,readKey,read,write,terminal。
- `process`: spawn,current,list；进程对象 wait/getStatus/destroy。
- 其他模块规划 device,hardware,system,storage,network,ipc,thread,time,random,encoding,json,window,graphics。

`device.get` 根据权限取得设备对象，非文件描述符。内核获得受授权 MMIO 区域，按明确宽度访问，硬件操作不可被消除或乱序。裸机目标可以不链接宿主 IO 服务。例：设备 `display.setResolution(...)`；硬件 `hardware.register("CNTVCT_EL0").read()`。具体能力接口及错误模型将分阶段验证。

## 编译模型

Lexer → Parser → AST → 类型/语义与作用域 → DAG/CFG → 影响范围分析 → 数学规则重写 → 生命周期/布局 → IR → AArch64。对输入、控制流、对象、外部副作用传播不确定性；可证明相互独立时去除依赖。使用树哈希、模式索引、项重写，后续 E-Graph。O0 必要安全分析，O1 局部，O2 跨函数默认，O3 深度；时间/内存/重写预算限制可选优化，超预算保守处理，不降低安全。增量分析通过依赖图和函数摘要复用。语义、精度、安全不随优化等级变化。

## ARM64 与持久化

初始目标 QEMU virt、AArch64 little-endian、ELF、AAPCS64；LLVM 原规划，允许以受控直接后端启动并明确局限。裸机 P0 UART PL011、Generic Timer、GICv3，后续 VirtIO Block/Input/GPU/Network。MMU、异常向量、中断、系统调用、独立虚拟地址空间、权限、跨进程共享内存。系统资源为对象。真实 SoC 需单独适配。

自举路线：第一代 Java 编译器 → Virel 编译器 → Virel 内核 → 系统内原生编译器/编辑器。原生持久执行继承 CilExec：WAL、Checkpoint、COW、组提交、增量恢复；保存进程与线程逻辑状态及必要寄存器/内存、IPC、计时器、权限、文件事务；设备恢复必须重新初始化，网络等外部效果使用幂等/日志等机制，无法保证任意外部效果 exactly-once。20ms 损失上限为待验证目标，不能当成保障。持久化需定义一致性恢复点与版本/硬件兼容性。

## 未定细节

类型约束/ABI 显式描述、数值近似精度与 `%` 的负数定义、异常 ABI、link 是否保留、集合值语义的完整边界、对象相等性、初始化和调度并发语义需在实现前补充并通过测试固定。

### v0.1 模块链接阶段约定（P2c）

- `import` 和 `include` 仅在文件顶层出现；路径相对声明所在文件，入口文件目录是项目边界，不允许绝对路径、越界和符号链接逃逸。
- 导入仅公开当前文件明确声明的函数和常量，不隐式转发其导入；同文件重复导入幂等，冲突和循环依赖报错。函数按限定名称及参数数量解析；模块内命名空间按由近到远的词法路径搜索。
- `include` 的顶层初始化按源顺序执行，每个真实文件每个程序最多一次（包括递归包含）；单纯 import 不触发初始化。顶层普通变量不能跨模块或直接被函数引用。
- P2c 命名空间只容纳静态声明；private 文件级定义仅本文件可访问，namespace 中 private 仅该命名空间及其后代可访问。对象、可执行命名空间初始化和共享可变状态不属于此阶段。

### v0.1 集合阶段约定（P3a）

数组为值语义：`b = a` 后修改 `a[i]` 不应改变 `b[i]`。P3a 使用不可变后备数组和写入时复制实现（暂未做唯一引用优化）；迭代读取开始时的快照。索引从 0 开始，`#a` 返回长度；负数/长度以外的索引、负数或超容量分配触发安全 trap。支持一维同质整数数组、字面量、`array.fill(length, value)`、索引赋值（含复合运算）、`==`/`!=` 逐值比较和内容打印。暂不支持数组函数签名、异质/多维数组、数组其他库函数、Map。当前有限堆区域只递增分配并在耗尽时 trap，不回收、不重用，不能据此宣称已完成垃圾回收或虚拟地址空间隔离。

### v0.1 函数类型特化阶段约定（P3b）

参数与返回值正常情况下不标注类型。按调用时确定的实参类型向量进行静态函数特化，同一签名复用机器码；按参数个数解析重载。已有整数、布尔、一维整数数组类型均可作为参数与返回值，数组保持值语义。无返回值函数允许 `return` 或自然结束，其结果不能用于表达式；有返回值函数要求所有路径显式返回同一具体类型（保守控制流检查），无可推导返回类型的纯递归循环报错。直接和相互递归可通过具体返回路径推断。未调用的通用函数执行结构/链接检查，具体类型检查推迟至实例化。512 个具体签名和 500,000 次 AST 访问为启动版的确定性编译预算；超预算报错，不跳过安全分析。这里的影响范围传播只用于返回类型推导，尚不是完整优化器或污点分析。

### v0.1 Unicode 字符串阶段约定（P3c）

字符串是不可变值，支持局部变量及函数参数/返回。长度 `#s`、索引 `s[i]` 和 foreach 以 Unicode 标量为单位（非 UTF-8 字节数、非字素簇），索引返回单标量字符串。采用可见值比较，不暴露后备地址，类型不同的相等比较在本阶段拒绝。含字符串的 `+` 将整数、布尔转换为十进制/true/false 后拼接；`string(value)` 可显式转换。支持 `string.length(s)`、`string.slice(s,start,end)`（起点含、终点不含）、`string.codePointAt(s,i)`、`string.fromCodePoint(n)`、`string.indexOf(s,needle)`（找不到 -1、空模式 0）及 `string.contains`。禁止负索引、切片越界、代理区和超出 U+10FFFF 的标量；合法 U+0000 不作为字符串结束标记。输出为 UTF-8。暂不实现规范化、字素簇算法、完整字符串标准库或自动堆回收。
