import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class Diagnostic extends RuntimeException {
    final boolean located;
    Diagnostic(int line,int col,String msg){super(line+":"+col+": "+msg);located=false;}
    Diagnostic(Tok t,String msg){super((t.source().isEmpty()?"":t.source()+":")+t.line()+":"+t.col()+": "+msg);located=!t.source().isEmpty();}
}
