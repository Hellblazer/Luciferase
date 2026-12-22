package com.hellblazer.luciferase.sparse.gpu;

import com.hellblazer.luciferase.sparse.core.SparseVoxelData;
import com.hellblazer.luciferase.sparse.core.SparseVoxelNode;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code getOutputImage()} returns a read-only view, and a view starts big-endian whatever the buffer it views is
 * (Luciferase-r8jrw). The renderer writes the pixels in the buffer's order (native, from {@code memAlloc}), so a caller
 * that read an int from the view got the bytes swapped. No native library is loaded: the buffer is set directly.
 */
class OutputImageByteOrderTest {

    @Test
    void theViewKeepsTheByteOrderOfTheBufferAndIsReadOnly() {
        var renderer = new Stub();
        for (var order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN }) {
            var pixels = ByteBuffer.allocateDirect(16).order(order);
            pixels.putInt(0, 0x11223344);
            renderer.outputImage = pixels;
            var view = renderer.getOutputImage();
            assertEquals(order, view.order(), "the view has the order of the buffer");
            assertEquals(0x11223344, view.getInt(0), "an int read from the view is the int written to the buffer, " + order);
            assertThrows(java.nio.ReadOnlyBufferException.class, () -> view.putInt(0, 1), "the view is read-only");
        }
    }

    private static class Stub extends AbstractOpenCLRenderer<SparseVoxelNode, SparseVoxelData<SparseVoxelNode>> {
        Stub() { super(4, 1, null); }
        @Override protected String getRendererName() { return "Stub"; }
        @Override protected String getKernelSource() { return ""; }
        @Override protected String getKernelEntryPoint() { return "stub"; }
        @Override protected boolean hasDataUploaded() { return false; }
        @Override protected void allocateTypeSpecificBuffers() { }
        @Override protected void uploadDataBuffers(SparseVoxelData<SparseVoxelNode> data) { }
        @Override protected void setKernelArguments() { }
        @Override protected void readTypeSpecificResults() { }
        @Override protected void disposeTypeSpecificBuffers() { }
        @Override protected int computePixelColor(float hitX, float hitY, float hitZ, float distance, float[] extraData) { return 0; }
    }
}
