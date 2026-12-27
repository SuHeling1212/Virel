import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

record Tok(Kind kind, String text, int line, int col, String source) {
    Tok(Kind kind,String text,int line,int col){this(kind,text,line,col,"");}
    public String toString() { return kind+"("+text.replace("\n","\\n")+")@"+line+":"+col; }
}
