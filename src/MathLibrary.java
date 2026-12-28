import java.util.Set;

/** Virel source compiled into the target. No host math calls at execution time. */
final class MathLibrary {
    static final Set<String> names=Set.of("math.gcd/2","math.lcm/2","math.sum/1","math.pow/2","math.abs/1","math.min/2","math.max/2","math.pi","math.e","math.exp/1","math.ln/1",
        "math.log/1","math.log/2","math.sin/1","math.cos/1","math.tan/1",
        "math.atan/1","math.asin/1","math.acos/1","math.sqrt/2","math.sqrt/1","math.floor/1","math.ceil/1","math.round/1");
    static String source() throws java.io.IOException {
        try(var in=MathLibrary.class.getResourceAsStream("/stdlib/math.vir")){
            if(in==null)throw new java.io.IOException("missing stdlib/math.vir");
            return new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
