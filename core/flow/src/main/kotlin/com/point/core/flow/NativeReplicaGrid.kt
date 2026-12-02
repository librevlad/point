package com.point.core.flow

import kotlin.math.abs

internal data class NativeGridEntry(val r:Int,val c:Int,val endR:Int,val endC:Int,val cell:SpatialCell)
internal data class NativeReplicaGrid(val x:List<Float>,val y:List<Float>,val entries:List<NativeGridEntry>,
    val recovery:List<SpatialCell>) {
    val columns:Int get()=x.size-1
    val rows:Int get()=y.size-1
}

/** Never drop an overlapping cell or exceed Word's 63-column limit. */
internal fun nativeReplicaGrid(page:SpatialDocument,maxColumns:Int=63,maxRows:Int=300):NativeReplicaGrid? {
    if(!page.width.isFinite()||!page.height.isFinite()||page.width<=0||page.height<=0||page.cells.size>2000)return null
    fun axis(extent:Float,points:List<Float>,tolerance:Float):List<Float>{
        val result=mutableListOf(0f)
        points.filter{it.isFinite()&&it>tolerance&&it<extent-tolerance}.sorted().forEach{
            if(it-result.last()>tolerance)result+=it
        }
        result+=extent;return result
    }
    val ruled=page.cells.filter{it.border}
    val free=page.cells.filterNot{it.border}
    val tx=maxOf(1f,page.width/450f);val ty=maxOf(1f,page.height/650f)
    fun xFor(c:List<SpatialCell>,t:Float)=axis(page.width,c.flatMap{listOf(it.box.left,it.box.right)},t)
    fun yFor(c:List<SpatialCell>,t:Float)=axis(page.height,c.flatMap{listOf(it.box.top,it.box.bottom)},t)
    var x=xFor(page.cells,tx);var y=yFor(page.cells,ty)
    if(x.size-1>maxColumns)x=xFor(ruled,tx)
    if(y.size-1>maxRows)y=yFor(ruled,ty)
    if(x.size-1>maxColumns||y.size-1>maxRows)return null
    fun List<Float>.near(v:Float)=indices.minByOrNull{abs(this[it]-v)}?:0
    val cols=x.size-1;val rows=y.size-1
    val occupied=BooleanArray(cols*rows)
    val entries=mutableListOf<NativeGridEntry>();val recovery=mutableListOf<SpatialCell>()
    for(cell in ruled+free.sortedWith(compareBy<SpatialCell>{it.box.top}.thenBy{it.box.left})){
        val b=cell.box
        if(!listOf(b.left,b.top,b.right,b.bottom).all{it.isFinite()}||b.width<=0||b.height<=0){
            if(cell.text.isNotBlank())recovery+=cell;continue
        }
        val c=x.near(b.left).coerceAtMost(cols-1);val r=y.near(b.top).coerceAtMost(rows-1)
        val endC=x.near(b.right).coerceIn(c+1,cols)-1
        val endR=y.near(b.bottom).coerceIn(r+1,rows)-1
        if((r..endR).any{rr->(c..endC).any{cc->occupied[rr*cols+cc]}}){
            if(cell.text.isNotBlank())recovery+=cell;continue
        }
        for(rr in r..endR)for(cc in c..endC)occupied[rr*cols+cc]=true
        entries+=NativeGridEntry(r,c,endR,endC,cell)
    }
    return NativeReplicaGrid(x,y,entries,recovery)
}

internal fun measuredAlignment(cell:SpatialCell):String {
    if(!cell.border||cell.textLines.isEmpty()||cell.box.width<=0)return "left"
    val b=cell.textLines.map{it.box}.reduce(Box::union)
    val left=(b.left-cell.box.left).coerceAtLeast(0f)
    val right=(cell.box.right-b.right).coerceAtLeast(0f)
    val tolerance=maxOf(cell.box.width*0.08f,b.height*0.4f)
    return when {
        abs(left-right)<=tolerance && minOf(left,right)>b.height*0.15f -> "center"
        right<left*0.4f && left>tolerance -> "right"
        else->"left"
    }
}

/** Independent measured tables, not a flat list of OCR fragments. */
internal fun spatialDataPlan(page:SpatialDocument):SheetPlan {
    val ruled=page.cells.filter{it.border}
    val free=page.cells.filterNot{it.border}.filter{it.text.isNotBlank()}
    val rows=mutableListOf<List<String>>();val tables=mutableListOf<IntRange>()
    data class Block(val top:Float,val left:Float,val rows:List<List<String>>,val table:Boolean)
    val blocks=free.map{Block(it.box.top,it.box.left,listOf(listOf(it.text)),false)}.toMutableList()
    val remaining=ruled.toMutableList()
    val tolerance=maxOf(2f,page.width/350f)
    fun adjacent(a:Box,b:Box):Boolean {
        val xOverlap=minOf(a.right,b.right)-maxOf(a.left,b.left)
        val yOverlap=minOf(a.bottom,b.bottom)-maxOf(a.top,b.top)
        return (xOverlap>tolerance&&(abs(a.bottom-b.top)<=tolerance||abs(b.bottom-a.top)<=tolerance))||
            (yOverlap>tolerance&&(abs(a.right-b.left)<=tolerance||abs(b.right-a.left)<=tolerance))
    }
    while(remaining.isNotEmpty()){
        val component=mutableListOf(remaining.removeAt(0));var i=0
        while(i<component.size){
            val next=remaining.filter{adjacent(component[i].box,it.box)}
            remaining.removeAll(next.toSet());component+=next;i++
        }
        fun axis(values:List<Float>):List<Float>{
            val out=mutableListOf<Float>()
            for(v in values.sorted())if(out.isEmpty()||v-out.last()>tolerance)out+=v
            return out
        }
        val x=axis(component.flatMap{listOf(it.box.left,it.box.right)})
        val y=axis(component.flatMap{listOf(it.box.top,it.box.bottom)})
        if(x.size<2||y.size<2||x.size*y.size>40000){
            component.filter{it.text.isNotBlank()}.forEach{blocks+=Block(it.box.top,it.box.left,listOf(listOf(it.text)),false)}
            continue
        }
        val data=Array(y.size-1){Array(x.size-1){""}}
        for(cell in component.sortedBy{it.box.top}){
            val r=y.indices.minByOrNull{abs(y[it]-cell.box.top)}!!.coerceAtMost(y.size-2)
            val c=x.indices.minByOrNull{abs(x[it]-cell.box.left)}!!.coerceAtMost(x.size-2)
            if(data[r][c].isNotBlank()){
                if(cell.text.isNotBlank())blocks+=Block(cell.box.top,cell.box.left,listOf(listOf(cell.text)),false)
            }else data[r][c]=cell.text
        }
        blocks+=Block(y.first(),x.first(),data.map{it.toList()},true)
    }
    for(block in blocks.sortedWith(compareBy<Block>{it.top}.thenBy{it.left})){
        if(block.table&&rows.isNotEmpty())rows+=listOf("")
        val start=rows.size
        rows+=block.rows
        if(block.table)tables+=start until rows.size
    }
    return SheetPlan(rows,emptySet(),tables=tables)
}
