import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

record Node(String tag,String value,Tok at,List<Node> children){
    Node { children=List.copyOf(children); }
    String dump(){StringBuilder b=new StringBuilder();dump(b,0);return b.toString();}
    void dump(StringBuilder b,int depth){b.append("  ".repeat(depth)).append(tag);if(!value.isEmpty())b.append(" ").append(value.replace("\n","\\n").replace("\r","\\r"));b.append('\n');children.forEach(n->n.dump(b,depth+1));}
}
