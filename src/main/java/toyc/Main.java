package toyc;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        String source = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        Program program = new Parser(new Lexer(source).lex()).parseProgram();
        boolean optimize = Arrays.asList(args).contains("-opt");
        System.out.print(new CodeGen(program, optimize).generate());
    }
}
