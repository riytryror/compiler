package toyc;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

final class CodeGen {
    private static final String[] LOCAL_REGS = {
            "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11"
    };
    // t0 is reserved for addresses, stack pops and argument shuffling.
    private static final String[] TEMP_REGS = {"t1", "t2", "t3", "t4", "t5", "t6"};

    private final Program program;
    private final boolean optimize;
    private final StringBuilder asm = new StringBuilder();
    private final Scope scope = new Scope();
    private final Map<String, Integer> globalInitializers = new LinkedHashMap<>();
    private final Map<String, FuncDef> funcs = new LinkedHashMap<>();
    private int labelId;
    private int localIndex;
    private int localRegisterCount;
    private int nextLocalRegister;
    private String endLabel;
    private final ArrayDeque<String> breakLabels = new ArrayDeque<>();
    private final ArrayDeque<String> continueLabels = new ArrayDeque<>();

    CodeGen(Program program, boolean optimize) {
        this.program = program;
        this.optimize = optimize;
    }

    String generate() {
        collectGlobalsAndFuncs();
        emitData();
        asm.append(".text\n");
        asm.append(".globl main\n");
        for (FuncDef f : funcs.values()) emitFunc(f);
        return asm.toString();
    }

    private void collectGlobalsAndFuncs() {
        for (Top top : program.tops) {
            if (top instanceof FuncDef f) {
                funcs.put(f.name, f);
                scope.put(f.name, Symbol.func(f.returnsInt));
            } else if (top instanceof Decl d) {
                int value = evalConst(d.init);
                if (d.isConst) {
                    scope.put(d.name, Symbol.constant(value));
                } else {
                    String label = "g_" + d.name;
                    scope.put(d.name, Symbol.var(true, 0, label));
                    globalInitializers.put(label, value);
                }
            }
        }
    }

    private void emitData() {
        if (globalInitializers.isEmpty()) return;
        asm.append(".data\n");
        for (Map.Entry<String, Integer> e : globalInitializers.entrySet()) {
            asm.append(".globl ").append(e.getKey()).append('\n');
            asm.append(e.getKey()).append(":\n");
            asm.append("  .word ").append(e.getValue()).append('\n');
        }
    }

    private void emitFunc(FuncDef f) {
        int slots = f.params.size() + countVars(f.body);
        localRegisterCount = optimize ? Math.min(LOCAL_REGS.length, slots) : 0;
        int stackSlots = slots - localRegisterCount;
        int frame = align16(8 + localRegisterCount * 4 + stackSlots * 4);
        localIndex = 0;
        nextLocalRegister = 0;
        endLabel = label(".Lend_" + f.name);
        scope.push();
        asm.append(f.name).append(":\n");
        asm.append("  addi sp, sp, -").append(frame).append('\n');
        asm.append("  sw ra, ").append(frame - 4).append("(sp)\n");
        asm.append("  sw s0, ").append(frame - 8).append("(sp)\n");
        for (int i = 0; i < localRegisterCount; i++) {
            asm.append("  sw ").append(LOCAL_REGS[i]).append(", ")
                    .append(frame - 12 - i * 4).append("(sp)\n");
        }
        asm.append("  addi s0, sp, ").append(frame).append('\n');
        for (int i = 0; i < f.params.size(); i++) {
            Symbol param = allocVar();
            scope.put(f.params.get(i), param);
            if (i < 8) {
                storeSymbolFromRegister(param, "a" + i);
            } else {
                asm.append("  lw t0, ").append((i - 8) * 4).append("(s0)\n");
                storeSymbolFromRegister(param, "t0");
            }
        }
        emitBlock(f.body);
        if (!f.returnsInt) asm.append("  li a0, 0\n");
        asm.append(endLabel).append(":\n");
        asm.append("  lw ra, ").append(frame - 4).append("(sp)\n");
        for (int i = 0; i < localRegisterCount; i++) {
            asm.append("  lw ").append(LOCAL_REGS[i]).append(", ")
                    .append(frame - 12 - i * 4).append("(sp)\n");
        }
        asm.append("  lw s0, ").append(frame - 8).append("(sp)\n");
        asm.append("  addi sp, sp, ").append(frame).append('\n');
        asm.append("  ret\n");
        scope.pop();
    }

    private int countVars(Stmt stmt) {
        if (stmt instanceof DeclStmt d) return d.decl.isConst ? 0 : 1;
        if (stmt instanceof Block b) {
            int n = 0;
            for (Stmt s : b.stmts) n += countVars(s);
            return n;
        }
        if (stmt instanceof IfStmt i) return countVars(i.thenStmt) + (i.elseStmt == null ? 0 : countVars(i.elseStmt));
        if (stmt instanceof WhileStmt w) return countVars(w.body);
        return 0;
    }

    private int allocSlot() {
        localIndex++;
        return -8 - localRegisterCount * 4 - localIndex * 4;
    }

    private Symbol allocVar() {
        if (nextLocalRegister < localRegisterCount) {
            return Symbol.registerVar(LOCAL_REGS[nextLocalRegister++]);
        }
        return Symbol.var(false, allocSlot(), null);
    }

    private void storeSymbolFromRegister(Symbol symbol, String register) {
        if (symbol.register != null) {
            if (!symbol.register.equals(register)) {
                asm.append("  mv ").append(symbol.register).append(", ").append(register).append('\n');
            }
        } else {
            asm.append("  sw ").append(register).append(", ").append(symbol.offset).append("(s0)\n");
        }
    }

    private void emitStmt(Stmt stmt) {
        if (stmt instanceof Block b) emitBlock(b);
        else if (stmt instanceof EmptyStmt) {
            // no-op
        } else if (stmt instanceof ExprStmt e) emitExpr(e.expr);
        else if (stmt instanceof AssignStmt a) {
            if (optimize && emitDirectRegisterUpdate(a)) return;
            emitExpr(a.expr);
            storeVar(a.name);
        } else if (stmt instanceof DeclStmt d) emitDecl(d.decl);
        else if (stmt instanceof IfStmt i) emitIf(i);
        else if (stmt instanceof WhileStmt w) emitWhile(w);
        else if (stmt instanceof BreakStmt) asm.append("  j ").append(breakLabels.peek()).append('\n');
        else if (stmt instanceof ContinueStmt) asm.append("  j ").append(continueLabels.peek()).append('\n');
        else if (stmt instanceof ReturnStmt r) {
            if (r.expr != null) emitExpr(r.expr);
            else asm.append("  li a0, 0\n");
            asm.append("  j ").append(endLabel).append('\n');
        }
    }

    private void emitBlock(Block b) {
        scope.push();
        for (Stmt s : b.stmts) emitStmt(s);
        scope.pop();
    }

    private void emitDecl(Decl d) {
        if (d.isConst) {
            scope.put(d.name, Symbol.constant(evalConst(d.init)));
            return;
        }
        Symbol symbol = allocVar();
        scope.put(d.name, symbol);
        emitExpr(d.init);
        storeSymbolFromRegister(symbol, "a0");
    }

    private void emitIf(IfStmt i) {
        String elseLabel = label(".Lelse");
        String done = label(".Lendif");
        emitBranchIfFalse(i.cond, i.elseStmt == null ? done : elseLabel);
        emitStmt(i.thenStmt);
        asm.append("  j ").append(done).append('\n');
        if (i.elseStmt != null) {
            asm.append(elseLabel).append(":\n");
            emitStmt(i.elseStmt);
        }
        asm.append(done).append(":\n");
    }

    private void emitWhile(WhileStmt w) {
        String begin = label(".Lwhile");
        String done = label(".Lwend");
        breakLabels.push(done);
        continueLabels.push(begin);
        asm.append(begin).append(":\n");
        emitBranchIfFalse(w.cond, done);
        emitStmt(w.body);
        asm.append("  j ").append(begin).append('\n');
        asm.append(done).append(":\n");
        continueLabels.pop();
        breakLabels.pop();
    }

    private boolean emitDirectRegisterUpdate(AssignStmt assignment) {
        Symbol target = scope.get(assignment.name);
        if (target.register == null || !(assignment.expr instanceof BinaryExpr binary)
                || !(binary.left instanceof VarExpr variable)
                || !variable.name.equals(assignment.name)
                || !(binary.right instanceof NumExpr number)) {
            return false;
        }
        long delta;
        if (binary.op.equals("+")) delta = number.value;
        else if (binary.op.equals("-")) delta = -(long) number.value;
        else return false;
        if (!fitsImm12(delta)) return false;
        asm.append("  addi ").append(target.register).append(", ").append(target.register)
                .append(", ").append(delta).append('\n');
        return true;
    }

    private void emitBranchIfFalse(Expr condition, String falseLabel) {
        if (optimize && condition instanceof VarExpr variable) {
            Symbol symbol = scope.get(variable.name);
            if (symbol.register != null) {
                asm.append("  beqz ").append(symbol.register).append(", ").append(falseLabel).append('\n');
                return;
            }
        }
        if (optimize && condition instanceof BinaryExpr binary
                && binary.left instanceof VarExpr variable
                && binary.right instanceof NumExpr number) {
            Symbol symbol = scope.get(variable.name);
            if (symbol.register != null && emitRegisterComparisonBranch(
                    symbol.register, binary.op, number.value, falseLabel)) {
                return;
            }
        }
        emitExpr(condition);
        asm.append("  beqz a0, ").append(falseLabel).append('\n');
    }

    private boolean emitRegisterComparisonBranch(String register, String op, int value, String falseLabel) {
        String branch = switch (op) {
            case "<" -> "bge";
            case ">" -> "ble";
            case "<=" -> "bgt";
            case ">=" -> "blt";
            case "==" -> "bne";
            case "!=" -> "beq";
            default -> null;
        };
        if (branch == null) return false;
        String right = "t0";
        if (value == 0) {
            right = "zero";
        } else {
            asm.append("  li t0, ").append(value).append('\n');
        }
        asm.append("  ").append(branch).append(' ').append(register).append(", ")
                .append(right).append(", ").append(falseLabel).append('\n');
        return true;
    }

    private void emitExpr(Expr expr) {
        emitExpr(expr, 0);
    }

    private void emitExpr(Expr expr, int tempDepth) {
        if (expr instanceof NumExpr n) asm.append("  li a0, ").append(n.value).append('\n');
        else if (expr instanceof VarExpr v) loadVar(v.name);
        else if (expr instanceof UnaryExpr u) emitUnary(u, tempDepth);
        else if (expr instanceof BinaryExpr b) emitBinary(b, tempDepth);
        else if (expr instanceof CallExpr c) emitCall(c);
    }

    private void emitUnary(UnaryExpr u, int tempDepth) {
        emitExpr(u.expr, tempDepth);
        switch (u.op) {
            case "-" -> asm.append("  neg a0, a0\n");
            case "!" -> asm.append("  seqz a0, a0\n");
            default -> { }
        }
    }

    private void emitBinary(BinaryExpr b, int tempDepth) {
        if (b.op.equals("&&")) {
            String falseLabel = label(".Landfalse");
            String done = label(".Landdone");
            emitExpr(b.left, tempDepth);
            asm.append("  beqz a0, ").append(falseLabel).append('\n');
            emitExpr(b.right, tempDepth);
            asm.append("  beqz a0, ").append(falseLabel).append('\n');
            asm.append("  li a0, 1\n");
            asm.append("  j ").append(done).append('\n');
            asm.append(falseLabel).append(":\n");
            asm.append("  li a0, 0\n");
            asm.append(done).append(":\n");
            return;
        }
        if (b.op.equals("||")) {
            String trueLabel = label(".Lortrue");
            String done = label(".Lordone");
            emitExpr(b.left, tempDepth);
            asm.append("  bnez a0, ").append(trueLabel).append('\n');
            emitExpr(b.right, tempDepth);
            asm.append("  bnez a0, ").append(trueLabel).append('\n');
            asm.append("  li a0, 0\n");
            asm.append("  j ").append(done).append('\n');
            asm.append(trueLabel).append(":\n");
            asm.append("  li a0, 1\n");
            asm.append(done).append(":\n");
            return;
        }
        if (optimize && b.right instanceof NumExpr n) {
            emitBinaryWithImmediate(b, n.value, tempDepth);
            return;
        }
        if (optimize && tempDepth < TEMP_REGS.length && !containsCall(b.right)) {
            String leftRegister = TEMP_REGS[tempDepth];
            emitExpr(b.left, tempDepth);
            asm.append("  mv ").append(leftRegister).append(", a0\n");
            emitExpr(b.right, tempDepth + 1);
            emitBinaryOp(b.op, leftRegister);
            return;
        }
        emitExpr(b.left, tempDepth);
        pushA0();
        emitExpr(b.right, tempDepth);
        popT0();
        emitBinaryOp(b.op, "t0");
    }

    private void emitBinaryWithImmediate(BinaryExpr b, int value, int tempDepth) {
        emitExpr(b.left, tempDepth);
        if (b.op.equals("+") && fitsImm12(value)) {
            asm.append("  addi a0, a0, ").append(value).append('\n');
            return;
        }
        long negated = -(long) value;
        if (b.op.equals("-") && fitsImm12(negated)) {
            asm.append("  addi a0, a0, ").append(negated).append('\n');
            return;
        }
        asm.append("  li t0, ").append(value).append('\n');
        emitBinaryOp(b.op, "a0", "t0");
    }

    private void emitBinaryOp(String op, String leftRegister) {
        emitBinaryOp(op, leftRegister, "a0");
    }

    private void emitBinaryOp(String op, String leftRegister, String rightRegister) {
        String result = "a0";
        switch (op) {
            case "+" -> asm.append("  add ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case "-" -> asm.append("  sub ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case "*" -> asm.append("  mul ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case "/" -> asm.append("  div ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case "%" -> asm.append("  rem ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case "<" -> asm.append("  slt ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append('\n');
            case ">" -> asm.append("  slt ").append(result).append(", ").append(rightRegister)
                    .append(", ").append(leftRegister).append('\n');
            case "<=" -> asm.append("  slt ").append(result).append(", ").append(rightRegister)
                    .append(", ").append(leftRegister).append("\n  xori a0, a0, 1\n");
            case ">=" -> asm.append("  slt ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append("\n  xori a0, a0, 1\n");
            case "==" -> asm.append("  sub ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append("\n  seqz a0, a0\n");
            case "!=" -> asm.append("  sub ").append(result).append(", ").append(leftRegister)
                    .append(", ").append(rightRegister).append("\n  snez a0, a0\n");
            default -> throw new RuntimeException("bad binary operator: " + op);
        }
    }

    private boolean containsCall(Expr expr) {
        if (expr instanceof CallExpr) return true;
        if (expr instanceof UnaryExpr u) return containsCall(u.expr);
        if (expr instanceof BinaryExpr b) return containsCall(b.left) || containsCall(b.right);
        return false;
    }

    private boolean fitsImm12(long value) {
        return value >= -2048 && value <= 2047;
    }

    private void emitCall(CallExpr c) {
        if (optimize && c.args.size() <= 8
                && (c.args.size() == 1 || c.args.stream().noneMatch(this::containsCall))) {
            for (int i = c.args.size() - 1; i >= 0; i--) {
                emitExpr(c.args.get(i));
                if (i > 0) asm.append("  mv a").append(i).append(", a0\n");
            }
            asm.append("  call ").append(c.name).append('\n');
            return;
        }
        int bytes = align16(c.args.size() * 4);
        if (bytes > 0) asm.append("  addi sp, sp, -").append(bytes).append('\n');
        for (int i = 0; i < c.args.size(); i++) {
            emitExpr(c.args.get(i));
            asm.append("  sw a0, ").append(i * 4).append("(sp)\n");
        }
        for (int i = 0; i < Math.min(8, c.args.size()); i++) {
            asm.append("  lw a").append(i).append(", ").append(i * 4).append("(sp)\n");
        }
        for (int i = 8; i < c.args.size(); i++) {
            asm.append("  lw t0, ").append(i * 4).append("(sp)\n");
            asm.append("  sw t0, ").append((i - 8) * 4).append("(sp)\n");
        }
        asm.append("  call ").append(c.name).append('\n');
        if (bytes > 0) asm.append("  addi sp, sp, ").append(bytes).append('\n');
    }

    private void loadVar(String name) {
        Symbol s = scope.get(name);
        if (s.kind == SymKind.CONST) {
            asm.append("  li a0, ").append(s.constValue).append('\n');
        } else if (s.global) {
            asm.append("  la t0, ").append(s.label).append('\n');
            asm.append("  lw a0, 0(t0)\n");
        } else if (s.register != null) {
            asm.append("  mv a0, ").append(s.register).append('\n');
        } else {
            asm.append("  lw a0, ").append(s.offset).append("(s0)\n");
        }
    }

    private void storeVar(String name) {
        Symbol s = scope.get(name);
        if (s.kind == SymKind.CONST) throw new RuntimeException("cannot assign const: " + name);
        if (s.global) {
            asm.append("  la t0, ").append(s.label).append('\n');
            asm.append("  sw a0, 0(t0)\n");
        } else if (s.register != null) {
            asm.append("  mv ").append(s.register).append(", a0\n");
        } else {
            asm.append("  sw a0, ").append(s.offset).append("(s0)\n");
        }
    }

    private void pushA0() {
        asm.append("  addi sp, sp, -16\n");
        asm.append("  sw a0, 12(sp)\n");
    }

    private void popT0() {
        pop("t0");
    }

    private void pop(String reg) {
        asm.append("  lw ").append(reg).append(", 12(sp)\n");
        asm.append("  addi sp, sp, 16\n");
    }

    private int evalConst(Expr e) {
        if (e instanceof NumExpr n) return n.value;
        if (e instanceof VarExpr v) return scope.get(v.name).constValue;
        if (e instanceof UnaryExpr u) {
            int x = evalConst(u.expr);
            return switch (u.op) {
                case "-" -> -x;
                case "!" -> x == 0 ? 1 : 0;
                default -> x;
            };
        }
        if (e instanceof BinaryExpr b) {
            int l = evalConst(b.left);
            if (b.op.equals("&&")) return l != 0 && evalConst(b.right) != 0 ? 1 : 0;
            if (b.op.equals("||")) return l != 0 || evalConst(b.right) != 0 ? 1 : 0;
            int r = evalConst(b.right);
            return switch (b.op) {
                case "+" -> l + r;
                case "-" -> l - r;
                case "*" -> l * r;
                case "/" -> l / r;
                case "%" -> l % r;
                case "<" -> l < r ? 1 : 0;
                case ">" -> l > r ? 1 : 0;
                case "<=" -> l <= r ? 1 : 0;
                case ">=" -> l >= r ? 1 : 0;
                case "==" -> l == r ? 1 : 0;
                case "!=" -> l != r ? 1 : 0;
                default -> throw new RuntimeException("bad const op: " + b.op);
            };
        }
        throw new RuntimeException("not a constant expression");
    }

    private String label(String prefix) {
        return prefix + "_" + (labelId++);
    }

    private int align16(int n) {
        return (n + 15) / 16 * 16;
    }
}
