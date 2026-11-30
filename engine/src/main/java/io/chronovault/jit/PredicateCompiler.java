package io.chronovault.jit;

import io.chronovault.exec.DType;
import io.chronovault.exec.Ev;
import java.lang.invoke.MethodHandles;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Compiles a predicate tree of numeric comparisons combined with AND/OR/NOT into a specialised
 * hidden class (ASM bytecode). The generated loop evaluates the predicate per row with
 * short-circuit branches and NULL checks, writing selected row indices.
 */
public final class PredicateCompiler implements Opcodes {
  private static final AtomicInteger SEQ = new AtomicInteger();

  private PredicateCompiler() {}

  /** Internal predicate tree after NOT push-down. */
  sealed interface P permits Cmp, And, Or {}

  record Cmp(String op, int col, boolean dbl, Object constVal, int col2) implements P {}

  record And(P l, P r) implements P {}

  record Or(P l, P r) implements P {}

  static String flip(String op) {
    return switch (op) {
      case "=" -> "!=";
      case "!=" -> "=";
      case "<" -> ">=";
      case "<=" -> ">";
      case ">" -> "<=";
      default -> "<";
    };
  }

  static String mirror(String op) {
    return switch (op) {
      case "<" -> ">";
      case "<=" -> ">=";
      case ">" -> "<";
      case ">=" -> "<=";
      default -> op;
    };
  }

  static boolean numericCol(Ev e) {
    return e instanceof Ev.ColEv c && (c.type == DType.LONG || c.type == DType.TIMESTAMP || c.type == DType.DOUBLE || c.type == DType.BOOL);
  }

  /** Converts an evaluator tree; returns null when unsupported. */
  static P convert(Ev e, boolean negate) {
    if (e instanceof Ev.Logic lg) {
      P l = convert(lg.l, negate);
      P r = convert(lg.r, negate);
      if (l == null || r == null) {
        return null;
      }
      boolean and = lg.op.equals("AND") != negate; // De Morgan
      return and ? new And(l, r) : new Or(l, r);
    }
    if (e instanceof Ev.Not n) {
      return convert(n.e, !negate);
    }
    if (e instanceof Ev.Cmp c) {
      String op = negate ? flip(c.op) : c.op;
      if (numericCol(c.l) && c.r instanceof Ev.ConstEv k && k.value instanceof Number) {
        Ev.ColEv col = (Ev.ColEv) c.l;
        boolean dbl = col.type == DType.DOUBLE;
        Object v = dbl ? (Object) k.num() : (Object) k.lng();
        if (!dbl && k.value instanceof Double d && d != Math.rint(d)) {
          return null; // long column vs fractional constant: leave to interpreter
        }
        return new Cmp(op, col.idx, dbl, v, -1);
      }
      if (numericCol(c.r) && c.l instanceof Ev.ConstEv k && k.value instanceof Number) {
        Ev.ColEv col = (Ev.ColEv) c.r;
        boolean dbl = col.type == DType.DOUBLE;
        if (!dbl && k.value instanceof Double d && d != Math.rint(d)) {
          return null;
        }
        return new Cmp(mirror(op), col.idx, dbl, dbl ? (Object) k.num() : (Object) k.lng(), -1);
      }
      if (numericCol(c.l) && numericCol(c.r) && (c.l.type == DType.DOUBLE) == (c.r.type == DType.DOUBLE)) {
        return new Cmp(op, ((Ev.ColEv) c.l).idx, c.l.type == DType.DOUBLE, null, ((Ev.ColEv) c.r).idx);
      }
    }
    return null;
  }

  public static CompiledFilter tryCompile(Ev e) {
    P p = convert(e, false);
    if (p == null) {
      return null;
    }
    try {
      return compile(p);
    } catch (Throwable t) {
      return null;
    }
  }

  static CompiledFilter compile(P p) throws Exception {
    String name = "io/chronovault/jit/JitFilter" + SEQ.incrementAndGet();
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
    cw.visit(V21, ACC_PUBLIC | ACC_FINAL, name, null, "java/lang/Object",
        new String[] {"io/chronovault/jit/CompiledFilter"});
    MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();

    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "filter", "([[J[[DI[I)I", null, null);
    mv.visitCode();
    // locals: 0 this, 1 l, 2 d, 3 n, 4 sel, 5 k, 6 i, 7.. column arrays
    Map<String, Integer> slots = new LinkedHashMap<>();
    collect(p, slots);
    int next = 7;
    for (Map.Entry<String, Integer> e : slots.entrySet()) {
      boolean dbl = e.getKey().startsWith("d");
      int col = Integer.parseInt(e.getKey().substring(1));
      mv.visitVarInsn(ALOAD, dbl ? 2 : 1);
      push(mv, col);
      mv.visitInsn(AALOAD);
      mv.visitVarInsn(ASTORE, next);
      e.setValue(next++);
    }
    mv.visitInsn(ICONST_0);
    mv.visitVarInsn(ISTORE, 5);
    mv.visitInsn(ICONST_0);
    mv.visitVarInsn(ISTORE, 6);
    Label loop = new Label();
    Label end = new Label();
    Label yes = new Label();
    Label no = new Label();
    mv.visitLabel(loop);
    mv.visitVarInsn(ILOAD, 6);
    mv.visitVarInsn(ILOAD, 3);
    mv.visitJumpInsn(IF_ICMPGE, end);
    gen(mv, p, yes, no, slots);
    mv.visitLabel(yes);
    mv.visitVarInsn(ALOAD, 4);
    mv.visitVarInsn(ILOAD, 5);
    mv.visitVarInsn(ILOAD, 6);
    mv.visitInsn(IASTORE);
    mv.visitIincInsn(5, 1);
    mv.visitLabel(no);
    mv.visitIincInsn(6, 1);
    mv.visitJumpInsn(GOTO, loop);
    mv.visitLabel(end);
    mv.visitVarInsn(ILOAD, 5);
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    MethodHandles.Lookup lk = MethodHandles.lookup().defineHiddenClass(cw.toByteArray(), true);
    return (CompiledFilter) lk.lookupClass().getDeclaredConstructor().newInstance();
  }

  private static void collect(P p, Map<String, Integer> slots) {
    switch (p) {
      case Cmp c -> {
        slots.putIfAbsent((c.dbl() ? "d" : "l") + c.col(), 0);
        if (c.col2() >= 0) {
          slots.putIfAbsent((c.dbl() ? "d" : "l") + c.col2(), 0);
        }
      }
      case And a -> {
        collect(a.l(), slots);
        collect(a.r(), slots);
      }
      case Or o -> {
        collect(o.l(), slots);
        collect(o.r(), slots);
      }
    }
  }

  private static void push(MethodVisitor mv, int v) {
    if (v <= 5) {
      mv.visitInsn(ICONST_0 + v);
    } else if (v < 128) {
      mv.visitIntInsn(BIPUSH, v);
    } else {
      mv.visitLdcInsn(v);
    }
  }

  private static void load(MethodVisitor mv, boolean dbl, int slot) {
    mv.visitVarInsn(ALOAD, slot);
    mv.visitVarInsn(ILOAD, 6);
    mv.visitInsn(dbl ? DALOAD : LALOAD);
  }

  private static void nullCheck(MethodVisitor mv, boolean dbl, int slot, Label no) {
    load(mv, dbl, slot);
    if (dbl) {
      mv.visitInsn(DUP2);
      mv.visitInsn(DCMPL);
      mv.visitJumpInsn(IFNE, no); // NaN != NaN
    } else {
      mv.visitLdcInsn(Long.MIN_VALUE);
      mv.visitInsn(LCMP);
      mv.visitJumpInsn(IFEQ, no);
    }
  }

  private static void gen(MethodVisitor mv, P p, Label yes, Label no, Map<String, Integer> slots) {
    switch (p) {
      case And a -> {
        Label mid = new Label();
        gen(mv, a.l(), mid, no, slots);
        mv.visitLabel(mid);
        gen(mv, a.r(), yes, no, slots);
      }
      case Or o -> {
        Label mid = new Label();
        gen(mv, o.l(), yes, mid, slots);
        mv.visitLabel(mid);
        gen(mv, o.r(), yes, no, slots);
      }
      case Cmp c -> {
        int s1 = slots.get((c.dbl() ? "d" : "l") + c.col());
        nullCheck(mv, c.dbl(), s1, no);
        int s2 = -1;
        if (c.col2() >= 0) {
          s2 = slots.get((c.dbl() ? "d" : "l") + c.col2());
          nullCheck(mv, c.dbl(), s2, no);
        }
        load(mv, c.dbl(), s1);
        if (s2 >= 0) {
          load(mv, c.dbl(), s2);
        } else {
          mv.visitLdcInsn(c.constVal());
        }
        mv.visitInsn(c.dbl() ? DCMPL : LCMP);
        int jop = switch (c.op()) {
          case "=" -> IFEQ;
          case "!=" -> IFNE;
          case "<" -> IFLT;
          case "<=" -> IFLE;
          case ">" -> IFGT;
          default -> IFGE;
        };
        mv.visitJumpInsn(jop, yes);
        mv.visitJumpInsn(GOTO, no);
      }
    }
  }
}
