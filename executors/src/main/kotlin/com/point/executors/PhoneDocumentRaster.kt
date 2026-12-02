package com.point.executors

import android.graphics.BitmapFactory
import com.point.core.flow.DocumentRaster
import com.point.core.flow.DocumentRasterReader

internal object PhoneDocumentRaster : DocumentRasterReader, com.point.core.flow.RegionMontageEncoder {
    override fun write(raster:DocumentRaster,path:String):Boolean=runCatching {
        val bitmap=android.graphics.Bitmap.createBitmap(raster.width,raster.height,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val row=IntArray(raster.width)
            for(y in 0 until raster.height) {
                for(x in row.indices){
                    val v=raster.gray[y*raster.width+x].toInt() and 255
                    row[x]=android.graphics.Color.rgb(v,v,v)
                }
                bitmap.setPixels(row,0,raster.width,0,y,raster.width,1)
            }
            java.io.File(path).outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
        } finally {bitmap.recycle()}
    }.getOrDefault(false)
    override fun read(path: String): DocumentRaster? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path,bounds)
        val rawW=bounds.outWidth; val rawH=bounds.outHeight
        if (rawW<=0 || rawH<=0) return null
        var sample=1
        while (maxOf(rawW,rawH)/sample>2048) sample*=2
        val bitmap=BitmapFactory.decodeFile(path,BitmapFactory.Options().apply { inSampleSize=sample }) ?: return null
        try {
            val w=bitmap.width; val h=bitmap.height
            if(w.toLong()*h>6_000_000) return null
            val gray=ByteArray(w*h)
            val row=IntArray(w)
            for(y in 0 until h) {
                bitmap.getPixels(row,0,w,0,y,w,1)
                for(x in 0 until w) {
                    val p=row[x]
                    gray[y*w+x]=(((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29) shr 8).toByte()
                }
            }
            DocumentRaster(rawW,rawH,w,h,gray)
        } finally { bitmap.recycle() }
    }.getOrNull()
}
