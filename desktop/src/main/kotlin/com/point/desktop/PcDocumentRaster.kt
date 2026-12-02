package com.point.desktop

import com.point.core.flow.DocumentRaster
import com.point.core.flow.DocumentRasterReader
import java.io.File
import javax.imageio.ImageIO

internal object PcDocumentRaster : DocumentRasterReader {
    override fun read(path:String):DocumentRaster? = runCatching {
        ImageIO.createImageInputStream(File(path))?.use { input ->
            val reader=ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input=input
                val rawW=reader.getWidth(0); val rawH=reader.getHeight(0)
                if(rawW<=0 || rawH<=0) return null
                val sample=((maxOf(rawW,rawH).toLong()+2047)/2048).toInt().coerceAtLeast(1)
                val image=reader.read(0,reader.defaultReadParam.apply { setSourceSubsampling(sample,sample,0,0) })
                val w=image.width; val h=image.height
                if(w.toLong()*h>6_000_000) return null
                val gray=ByteArray(w*h)
                val row=IntArray(w)
                for(y in 0 until h) {
                    image.getRGB(0,y,w,1,row,0,w)
                    for(x in 0 until w) {
                        val p=row[x]
                        gray[y*w+x]=(((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29) shr 8).toByte()
                    }
                }
                DocumentRaster(rawW,rawH,w,h,gray)
            } finally { reader.dispose() }
        }
    }.getOrNull()
}
