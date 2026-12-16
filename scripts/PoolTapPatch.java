import java.lang.classfile.*;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.*;
import java.nio.file.*;
import java.util.zip.*;
import java.io.*;
import java.util.Enumeration;

/** Writes a copy of buffer-pool's jar whose IoBufferPool tells PoolTap about every run it takes and gives back. */
public class PoolTapPatch {
    static final ClassDesc TAP = ClassDesc.of("com.ditchoom.quic.quiche.core.testing.PoolTap");
    public static void main(String[] a) throws Exception {
        try (ZipFile in = new ZipFile(a[0]); ZipOutputStream out = new ZipOutputStream(new FileOutputStream(a[1]))) {
            for (Enumeration<? extends ZipEntry> e = in.entries(); e.hasMoreElements();) {
                ZipEntry ze = e.nextElement();
                byte[] bytes = in.getInputStream(ze).readAllBytes();
                if (ze.getName().equals("com/ditchoom/buffer/pool/IoBufferPool.class")) bytes = patch(bytes);
                out.putNextEntry(new ZipEntry(ze.getName()));
                out.write(bytes);
                out.closeEntry();
            }
        }
    }
    static byte[] patch(byte[] bytes) {
        ClassFile cf = ClassFile.of();
        ClassModel m = cf.parse(bytes);
        ClassTransform take = ClassTransform.transformingMethodBodies(
            mm -> mm.methodName().stringValue().startsWith("takeRun$com_ditchoom"),
            (CodeBuilder cb, CodeElement ce) -> {
                if (ce instanceof ReturnInstruction r && r.opcode() == Opcode.ARETURN) {
                    cb.dup();
                    cb.invokestatic(TAP, "taken", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
                }
                cb.with(ce);
            });
        CodeTransform entry = new CodeTransform() {
            public void accept(CodeBuilder cb, CodeElement ce) { cb.with(ce); }
            public void atStart(CodeBuilder cb) {
                cb.aload(1);
                cb.invokestatic(TAP, "given", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
            }
        };
        ClassTransform give = ClassTransform.transformingMethodBodies(mm -> mm.methodName().stringValue().equals("giveBack"), entry);
        byte[] t1 = cf.transformClass(m, take); System.err.println("take only " + t1.length); byte[] r = cf.transformClass(cf.parse(t1), give); System.err.println("give " + r.length); System.err.println("patched " + bytes.length + " -> " + r.length); return r;
    }
}
