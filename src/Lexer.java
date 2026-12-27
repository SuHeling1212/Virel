import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class Lexer {
    final String s; int i,line=1,col=1;
    final List<Tok> out=new ArrayList<>();
    Lexer(String s){this.s=s;}
    char peek(int n){return i+n<s.length()?s.charAt(i+n):'\0';}
    char take(){char c=s.charAt(i++);if(c=='\n'){line++;col=1;}else col++;return c;}
    boolean starts(String p){return s.startsWith(p,i);}
    List<Tok> run(){
        while(i<s.length()){
            int l=line,c=col; char ch=peek(0);
            if(ch==' '||ch=='\t'||ch=='\r'){take();continue;}
            if(ch=='\n'||ch==';'){out.add(new Tok(Kind.SEP,String.valueOf(take()),l,c));continue;}
            if(starts("//")){while(i<s.length()&&peek(0)!='\n')take();continue;}
            if(starts("/*")){take();take();while(i<s.length()&&!starts("*/")){if(peek(0)=='\n')out.add(new Tok(Kind.SEP,"\n",line,col));take();}if(i==s.length())throw new Diagnostic(l,c,"unterminated comment");take();take();continue;}
            if(Character.isLetter(ch)||ch=='_'){
                int start=i;take();while(i<s.length()&&(Character.isLetterOrDigit(peek(0))||peek(0)=='_'))take();
                out.add(new Tok(Kind.ID,s.substring(start,i),l,c));continue;
            }
            if(ch>='0'&&ch<='9'){
                int start=i;take();
                if(ch=='0'&&(peek(0)=='x'||peek(0)=='X')){take();int begin=i;while(i<s.length()&&Character.digit(peek(0),16)>=0)take();if(i==begin)throw new Diagnostic(l,c,"expected hex digits");}
                else {while(peek(0)>='0'&&peek(0)<='9')take();if(peek(0)=='.'&&peek(1)>='0'&&peek(1)<='9'){take();while(peek(0)>='0'&&peek(0)<='9')take();}if(peek(0)=='e'||peek(0)=='E'){take();if(peek(0)=='+'||peek(0)=='-')take();int begin=i;while(peek(0)>='0'&&peek(0)<='9')take();if(begin==i)throw new Diagnostic(l,c,"expected exponent digits");}}
                out.add(new Tok(Kind.NUMBER,s.substring(start,i),l,c));continue;
            }
            if(ch=='"'){
                take();StringBuilder b=new StringBuilder();boolean closed=false;
                while(i<s.length()){char x=take();if(x=='"'){closed=true;break;}if(x=='\\'){if(i==s.length())break;char e=take();b.append(switch(e){case 'n'->'\n';case 'r'->'\r';case 't'->'\t';case '"'->'"';case '\\'->'\\';case '0'->'\0';default->throw new Diagnostic(line,col-1,"unknown escape: "+e);});}else b.append(x);}
                if(!closed)throw new Diagnostic(l,c,"unterminated string");out.add(new Tok(Kind.STRING,b.toString(),l,c));continue;
            }
            String op=null;for(String o:List.of("**","++","--","+=","-=","*=","/=","%=","==","!=","<=",">=","<<",">>"))if(starts(o)){op=o;break;}
            if(op!=null){for(int j=0;j<op.length();j++)take();out.add(new Tok(Kind.SYMBOL,op,l,c));continue;}
            if("(){}[],:.+-*/%<>=!~&|^#".indexOf(ch)>=0){take();out.add(new Tok(Kind.SYMBOL,String.valueOf(ch),l,c));continue;}
            throw new Diagnostic(l,c,"unexpected character: "+ch);
        }out.add(new Tok(Kind.EOF,"",line,col));return List.copyOf(out);
    }
}
// Generic immutable AST, with source location and structural children; type checking is separate.
