# Virel for VS Code

Open a .vir file for syntax highlighting, comment toggling and bracket pairing.
Type io. or array. for built-in completions. Snippet prefixes include func,
class, if, while, try and println.

## Compiler integration

Use a trusted workspace with the Virel repository and Java 21 (jdk.compiler).
Set virel.compilerPath in user settings to the absolute path of the virelc
launcher, or install it on PATH. Use Linux, macOS or a VS Code WSL window.
Open the command palette and choose Virel: Check Syntax or Virel: Build ARM64 ELF.
Both commands save the active file first. Syntax diagnostics run on save
unless virel.checkOnSave is disabled. The parser reports the first syntax error.
Build diagnostics for other modules are shown in Output > Virel.

The build uses arm64-virt-runtime and writes a fresh build/virel-*/ directory
under the workspace root. Set virel.optimization to 0, 1, 2 or 3.
This command does not grant hardware capabilities or start an emulator.

## Development

From this directory run node test.js and package with vsce package --no-dependencies.
The extension has no runtime npm dependencies.
