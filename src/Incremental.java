import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Per-session source snapshots. No executable or serialized cache is read from disk. */
final class Incremental {
    private record Parsed(String source, Node ast) {}
    private final LinkedHashMap<String,Parsed> cache=new LinkedHashMap<>(16,.75f,true);
    private final Map<String,Node> inputs=new LinkedHashMap<>();
    private Map<String,Node> built=Map.of();
    private byte[] image;
    private int parsed,reused;
    private long chars;

    Node parse(String path,String source){
        Parsed result=cache.get(path);
        if(result==null || !result.source.equals(source)){
            result=new Parsed(source,Modules.parseSource(path,source));
            Parsed old=cache.put(path,result);
            chars+=source.length()-(old==null?0:old.source.length());
            while(cache.size()>512 || chars>8_000_000)
                chars-=cache.pollFirstEntry().getValue().source.length();
            parsed++;
        }else reused++;
        inputs.put(path,result.ast);
        return result.ast;
    }
    private boolean unchanged(){
        if(image==null || built.size()!=inputs.size())return false;
        for(var entry:inputs.entrySet())
            if(built.get(entry.getKey())!=entry.getValue())return false;
        return true;
    }
    private void build(Path entry,Path output)throws IOException{
        inputs.clear();parsed=reused=0;
        Modules modules=new Modules(entry,this);
        Node program=modules.link(entry);
        for(Path path:modules.loaded.keySet())
            if(path.equals(output) || (Files.exists(output)&&Files.isSameFile(path,output)))
                throw new IOException("output aliases input");
        boolean hit=unchanged();
        if(!hit){
            byte[] next=Arm64.elf(new RuntimeArm64().image(program));
            built=Map.copyOf(inputs);
            image=next;
        }
        Path temp=Files.createTempFile(output.getParent(),".virelc-", ".tmp");
        try{
            Files.write(temp,image);
            Files.move(temp,output,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
        System.out.printf("ok parsed=%d reused=%d image=%s%n",parsed,reused,hit?"reused":"built");
    }
    void run(Path entry,Path output)throws IOException{
        var in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        output=output.toAbsolutePath().normalize();
        if(!output.toString().endsWith(".elf"))throw new IOException("expected .elf output");
        for(String command;(command=in.readLine())!=null;){
            if(command.equals("quit"))return;
            if(!command.equals("build")){System.out.println("error expected build or quit");continue;}
            try{build(entry,output);}
            catch(Diagnostic|IOException e){System.out.println("error "+e.getMessage());}
        }
    }
}
