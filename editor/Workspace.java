import java.io.*;
import java.nio.file.*;
import java.util.*;

final class Workspace {
    private final List<Document> documents=new ArrayList<>();
    private int selected=-1;
    Document current(){return documents.get(selected);}
    void open(String name) throws IOException {
        Path path=Path.of(name).toFile().getCanonicalFile().toPath();
        if(!path.toString().endsWith(".vir"))throw new IOException("expected .vir");
        for(int i=0;i<documents.size();i++)if(documents.get(i).path.equals(path)){selected=i;return;}
        documents.add(new Document(path));
        selected=documents.size()-1;
    }
    void select(int n){
        if(n<1||n>documents.size())throw new IllegalArgumentException("invalid document");
        selected=n-1;
    }
    boolean dirty(){return documents.stream().anyMatch(Document::dirty);}
    void list(Terminal terminal){
        for(int i=0;i<documents.size();i++){
            var d=documents.get(i);
            terminal.print((i==selected?"> ":"  ")+(i+1)+(d.dirty()?" * ":"   ")+d.path);
        }
    }
}
