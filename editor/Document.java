import java.io.*;
import java.nio.file.*;
import java.util.*;

final class Document {
    final Path path;
    private final List<String> lines = new ArrayList<>();
    private final Deque<Change> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
    private record Change(int index,String before,String after) {}
    private String saved;
    private final String newline;
    private final boolean trailing;

    Document(Path file) throws IOException {
        path=file;
        saved=Files.notExists(file)?null:Files.readString(file);
        String data=saved==null?"":saved;
        newline=data.contains("\r\n")?"\r\n":"\n";
        trailing=saved==null || data.endsWith("\n");
        if(!data.isEmpty()){
            lines.addAll(Arrays.asList(data.split("\\r?\\n",-1)));
            if(trailing) lines.removeLast();
        }
    }
    String text(){
        return String.join(newline,lines)+(trailing&&!lines.isEmpty()?newline:"");
    }
    boolean dirty(){return !text().equals(saved);}
    void show(Terminal term){
        for(int i=0;i<lines.size();i++)term.print((i+1)+" | "+lines.get(i));
    }
    void edit(String command,int number,String value){
        int i=command.equals("append")?lines.size():number-1;
        boolean insert=command.equals("insert")||command.equals("append");
        if(i<0 || i>=lines.size()+(insert?1:0))throw new IllegalArgumentException("invalid line");
        Change c=new Change(i,insert?null:lines.get(i),command.equals("delete")?null:value);
        apply(c);undo.push(c);redo.clear();
    }
    private void apply(Change c){
        if(c.before==null)lines.add(c.index,c.after);
        else if(c.after==null)lines.remove(c.index);
        else lines.set(c.index,c.after);
    }
    void history(boolean back){
        var from=back?undo:redo;
        if(from.isEmpty())throw new IllegalArgumentException("no history");
        var c=from.pop();
        apply(back?new Change(c.index,c.after,c.before):c);
        (back?redo:undo).push(c);
    }
    void save() throws IOException {
        String content=text();
        if(saved==null)Files.writeString(path,content,StandardOpenOption.CREATE_NEW);
        else {
            if(!Files.readString(path).equals(saved))throw new IOException("external change, save refused");
            if(content.equals(saved))return;
            Path tmp=Files.createTempFile(path.getParent(),".virel-", ".tmp");
            try {
                Files.writeString(tmp,content);
                if(Files.getFileAttributeView(path,java.nio.file.attribute.PosixFileAttributeView.class)!=null)
                    Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(path));
                Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        }
        saved=content;
    }
}
