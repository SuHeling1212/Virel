import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

record Fraction(BigInteger numerator,BigInteger denominator){
    @Override public String toString(){return numerator+"/"+denominator;}
}
