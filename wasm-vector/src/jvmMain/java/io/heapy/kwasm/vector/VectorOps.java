package io.heapy.kwasm.vector;

import io.heapy.kwasm.InternalKwasmApi;
import io.heapy.kwasm.ir.VectorKernel;
import io.heapy.kwasm.ir.VectorKernelSpec;
import io.heapy.kwasm.ir.VectorLoopKernel;
import io.heapy.kwasm.ir.VectorPoll;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;

@InternalKwasmApi
public final class VectorOps implements VectorKernel, VectorLoopKernel {
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
    private final int opcode;
    private final int left;
    private final int right;
    private final int output;

    public VectorOps(VectorKernelSpec spec) {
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

    @Override public int run(byte[] bytes, int p, int end, VectorPoll poll) {
        do {
            run(bytes, p);
            p += 16;
        } while (p < end && (poll == null || poll.advance()));
        return p;
    }

    static VectorLoopKernel copy(int source, int output) {
        return (bytes, p, end, poll) -> {
            do {
                LongVector value = LongVector.fromByteArray(LongVector.SPECIES_128, bytes, p + source, LE);
                value.intoByteArray(bytes, p + output, LE);
                p += 16;
            } while (p < end && (poll == null || poll.advance()));
            return p;
        };
    }

    static VectorLoopKernel fill(long low, long high, int output) {
        LongVector value = LongVector.fromArray(LongVector.SPECIES_128, new long[] {low, high}, 0);
        return (bytes, p, end, poll) -> {
            do {
                value.intoByteArray(bytes, p + output, LE);
                p += 16;
            } while (p < end && (poll == null || poll.advance()));
            return p;
        };
    }

    public static void add(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.add(b).intoByteArray(bytes, z, LE);
    }

    public static void sub(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.sub(b).intoByteArray(bytes, z, LE);
    }

    public static void mul(byte[] bytes, int x, int y, int z) {
        IntVector a = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, x, LE);
        IntVector b = IntVector.fromByteArray(IntVector.SPECIES_128, bytes, y, LE);
        a.mul(b).intoByteArray(bytes, z, LE);
    }
}
