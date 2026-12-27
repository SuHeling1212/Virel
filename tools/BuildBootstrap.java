import javax.tools.ToolProvider;

/** Build the project-owned compiler with the Java distribution's built-in compiler. */
class BuildBootstrap {
    public static void main(String[] args) {
        if (args.length != 2)
            throw new IllegalArgumentException("source and output directory required");
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null)
            throw new IllegalStateException("jdk.compiler is required");
        int status = compiler.run(null, System.out, System.err, "-source", "21", "-target", "21", "-encoding",
            "UTF-8", "-sourcepath",
            java.nio.file.Path.of(args[0]).getParent().toString() + java.io.File.pathSeparator
                + java.nio.file.Path.of(args[0]).getParent().resolve("../stdlib/arm64"),
            "-d", args[1], args[0]);
        if (status != 0)
            System.exit(status);
    }
}
