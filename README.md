# Virel / 维瑞尔

Virel is an experimental native systems programming language descended from FCL and CilExec. The ultimate goal is a self-hosted ARM64 operating system with durable execution.

- [Language specification v0.1](docs/specification.zh-CN.md)
- [Compiler and system roadmap](docs/roadmap.zh-CN.md)
- [Supply-chain policy](docs/supply-chain.md)

The specification is a design target, not a claim that every feature is implemented. See the roadmap for actual milestones and tests.

## Bootstrap frontend

Requires Java 21 with `jdk.compiler`. No Maven/Gradle or third-party jars.

```sh
./virelc --self-test
./virelc --tokens examples/language.vir
./virelc --ast examples/language.vir
./virelc --parse examples/language.vir
```

`--parse` validates syntax only, not types or program safety.
