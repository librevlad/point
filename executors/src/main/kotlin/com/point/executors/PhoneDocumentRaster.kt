package com.point.executors

import android.graphics.BitmapFactory
import com.point.core.flow.DocumentRaster
import com.point.core.flow.DocumentRasterReader

internal object PhoneDocumentRaster : DocumentRasterReader, com.point.core.flow.RegionMontageEncoder,
    com.point.core.flow.PrintRasterReader {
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
    override fun read(path:String):DocumentRaster?=readPrint(path)?.raster
    override fun readPrint(path: String): com.point.core.flow.PrintRaster? = runCatching {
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
            val colored=ByteArray(w*h)
            val row=IntArray(w)
            for(y in 0 until h) {
                bitmap.getPixels(row,0,w,0,y,w,1)
                for(x in 0 until w) {
                    val p=row[x]
                    val r=p shr 16 and 255;val g=p shr 8 and 255;val b=p and 255
                    val v=(r*77+g*150+b*29) shr 8
                    gray[y*w+x]=v.toByte()
                    val c=maxOf(r,g,b)-minOf(r,g,b)
                    if(c>22 && c>v*0.095 && v<235)colored[y*w+x]=1
                }
            }
            com.point.core.flow.PrintRaster(DocumentRaster(rawW,rawH,w,h,gray),colored)
        } finally { bitmap.recycle() }
    }.getOrNull()
}
