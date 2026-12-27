import java.io.*;
import java.nio.charset.StandardCharsets;

final class Terminal {
    private final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    private final PrintWriter out = new PrintWriter(System.out,true,StandardCharsets.UTF_8);
    String read(String prompt) throws IOException {
        if (System.console()!=null) { out.print(safe(prompt)); out.flush(); }
        return in.readLine();
    }
    void print(String value) { out.println(safe(value)); }
    private String safe(String text) {
        return text.replaceAll("[\\p{Cc}&&[^\\t\\n]]","�");
    }
}
