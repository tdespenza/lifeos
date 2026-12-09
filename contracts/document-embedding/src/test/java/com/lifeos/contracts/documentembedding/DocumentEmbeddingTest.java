package com.lifeos.contracts.documentembedding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

class DocumentEmbeddingTest {
    @Test
    void preservesProjectionVectors() {
        float[] embedding = DocumentEmbedding.embed("  private evidence  ", 8);
        int[] bits = new int[embedding.length];
        for (int i = 0; i < embedding.length; i++) {
            bits[i] = Float.floatToRawIntBits(embedding[i]);
        }
        assertArrayEquals(new int[] {0x3f6a9764, 0xbdc5c5c5, 0xbf47ce35, 0xbf5851ec,
                0xbef7b7b7, 0x3efa53ee, 0xbf319192, 0xbf0d7a48}, bits);
    }
}
