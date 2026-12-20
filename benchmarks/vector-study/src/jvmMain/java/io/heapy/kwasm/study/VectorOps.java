package io.heapy.kwasm.study;

import io.heapy.kwasm.ir.VectorKernel;
import io.heapy.kwasm.ir.VectorKernelSpec;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;

final class VectorOps implements VectorKernel {
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
    private final int opcode;
    private final int left;
    private final int right;
    private final int output;

    VectorOps(VectorKernelSpec spec) {
        opcode = spec.getOperation().getSubOpcode();
        left = spec.getLeft();
        right = spec.getRight();
        output = spec.getOutput();
    }

    @Override public void run(byte[] bytes, int p) {
        switch (opcode) {
            case 0xae -> add(bytes, p + left, p + right, p + output);
            case 0xb1 -> sub(bytes, p + left, p + right, p + output);
            case 0xb5 -> mul(bytes, p + left, p + right, p + output);
            default -> throw new AssertionError(opcode);
        }
    }

    static void add(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.add(b).intoByteArray(bytes, z, LE);
    }

    static void sub(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.sub(b).intoByteArray(bytes, z, LE);
    }

    static void mul(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.mul(b).intoByteArray(bytes, z, LE);
    }
}
