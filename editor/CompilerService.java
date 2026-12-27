import java.io.*;
import java.nio.file.*;

final class CompilerService {
    void run(Document document,boolean build,Terminal terminal) throws IOException,InterruptedException {
        String compiler=System.getProperty("virel.compiler");
        String source=document.path.toString();
        Path output=Files.createTempFile("virel-build-", ".elf");
        try {
            ProcessBuilder builder=build
                ?new ProcessBuilder(compiler,"--target","arm64-virt-runtime",source,"-o",output.toString())
                :new ProcessBuilder(compiler,"--parse",source);
            Process p=builder.redirectErrorStream(true).start();
            try(var reader=p.inputReader(java.nio.charset.StandardCharsets.UTF_8)){
                String line;
                while((line=reader.readLine())!=null)terminal.print(line);
            }
            if(p.waitFor()!=0)throw new IOException("compiler failed");
            if(build){
                Path target=Path.of(source+".elf");
                for(int i=1;Files.exists(target,LinkOption.NOFOLLOW_LINKS);i++)target=Path.of(source+"."+i+".elf");
                Files.copy(output,target);
                terminal.print("built "+target);
            }
        } finally {Files.deleteIfExists(output);}
    }
}
