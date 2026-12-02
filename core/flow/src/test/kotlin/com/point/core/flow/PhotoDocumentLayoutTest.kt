package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test

class PhotoDocumentLayoutTest {
    @Test fun `aligned words form editable rows with no invented text`() {
        val atoms = (0..2).flatMap { row ->
            (0..1).map { col ->
                val x = col * 300f
                val y = row * 25f
                Atom("$row-$col", "$row-$col", Box(x,y,x+50,y+15))
            }
        }
        val blocks = reconstructPhotoLayout(AtomLayer(atoms))
        assertEquals(1, blocks.size)
        assertEquals(listOf(listOf("0-0","0-1"),listOf("1-0","1-1"),listOf("2-0","2-1")), blocks.single().table)
    }

    @Test fun `one separated row is not guessed to be a table`() {
        val layer = AtomLayer(listOf(Atom("a","A",Box(0f,0f,10f,10f)), Atom("b","B",Box(100f,0f,110f,10f),confidence=0.4f)))
        val block = reconstructPhotoLayout(layer).single()
        assertTrue(block.table.isEmpty())
        assertTrue(block.lines.single().uncertain)
        assertEquals("A B", block.lines.single().text)
    }

    @Test fun `replica cannot replace a more complete reading`() {
        val blocks = listOf(ReplicaBlock(listOf(ReplicaLine("A B"))))
        assertTrue(replicaCoversText(blocks, "B A"))
        assertFalse(replicaCoversText(blocks, "A B C"))
        assertFalse(replicaCoversText(blocks, "A B B"))
    }
}
