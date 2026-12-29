# 单核 ARM64 virt 内核原型

在仓库根目录执行以下命令。构建依赖 Java 21，运行依赖 qemu-system-aarch64。

```sh
./kernel/build.sh
qemu-system-aarch64 -machine virt,gic-version=3 -cpu cortex-a57 -smp 1 -m 128M \
  -nodefaults -display none -monitor none -serial stdio -kernel build/kernel.elf
```

EL1 启动后等待一次计时器中断。两个 EL0 槽轮流运行，每次最多 6250000 个计时器 tick，主动让出、输出字节、异常或结束都会交还控制权。终端按到达顺序转发原始字节，多任务输出可能交错。任务结束后打印两个异常码并进入定时等待。默认任务各主动让出一次，再分别打印 A 和 B。

运行 `./tests/kernel.sh` 检查正常启动和一个任务访问 UART 异常后另一个仍能完成的情形。可以用 `./kernel/build.sh build/custom.elf a.vir b.vir` 替换两个任务。

local 作为预留的管理员对象，guest 作为第二个所有者。两者仅标识归属，尚无登录、鉴权或管理员特权。隔离由运行时的 EL0 槽及页表提供。任务固定在构建时装入，未实现动态进程、持久化、文件系统或图形界面。只验证 QEMU virt，不适用于真实设备安装。
