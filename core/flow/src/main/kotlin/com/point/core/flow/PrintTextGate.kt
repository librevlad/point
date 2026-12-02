package com.point.core.flow

import java.text.Normalizer
import kotlin.math.abs

/** An OCR-only proxy, never the original or the scan output. Chroma is a per-pixel mask. */
data class PrintRaster(val raster:DocumentRaster,val colored:ByteArray?=null)
fun interface PrintRasterReader { fun readPrint(path:String):PrintRaster? }
data class PrintReview(val text:String,val box:Box,val reason:String,val confidence:Float)
data class PrintedReading(val layer:AtomLayer,val review:List<PrintReview>)

fun printProxy(input:PrintRaster,removeRules:Boolean=true):DocumentRaster {
    val r=input.raster;val w=r.width;val h=r.height
    if(w !in 32..4096 || h !in 32..4096 || w.toLong()*h>12_000_000 || r.gray.size!=w*h)return r
    val color=input.colored?.takeIf{it.size==w*h}
    val sum=IntArray((w+1)*(h+1));val stride=w+1
    for(y in 0 until h){var s=0;for(x in 0 until w){s+=r.gray[y*w+x].toInt() and 255;sum[(y+1)*stride+x+1]=sum[y*stride+x+1]+s}}
    val rad=(w/115).coerceIn(7,25)
    val flat=ByteArray(w*h)
    val dark=BooleanArray(w*h)
    for(y in 0 until h)for(x in 0 until w){
        val l=maxOf(0,x-rad);val t=maxOf(0,y-rad);val right=minOf(w,x+rad+1);val b=minOf(h,y+rad+1)
        val mean=(sum[b*stride+right]-sum[t*stride+right]-sum[b*stride+l]+sum[t*stride+l])/((right-l)*(b-t))
        val i=y*w+x;val v=r.gray[i].toInt() and 255
        val normalized=(v*255/maxOf(85,mean)).coerceIn(0,255)
        flat[i]=if(color?.get(i)?.toInt()==1)255.toByte() else normalized.toByte()
        dark[i]=normalized<190
    }
    val lines=BooleanArray(w*h)
    fun scan(horizontal:Boolean){
        val length=if(horizontal)w else h;val count=if(horizontal)h else w
        val minimum=if(horizontal)maxOf(30,w/26)else maxOf(18,h/65)
        fun index(a:Int,b:Int)=if(horizontal)b*w+a else a*w+b
        for(b in 0 until count){var start=-1
            for(a in 0..length){
                if(a<length && dark[index(a,b)]){if(start<0)start=a}
                else if(start>=0){
                    if(a-start>=minimum)for(i in start until a)for(j in maxOf(0,b-1)..minOf(count-1,b+1))lines[index(i,j)]=true
                    start=-1
                }
            }
        }
    }
    if(removeRules){scan(true);scan(false)}
    for(i in flat.indices)if(lines[i])flat[i]=255.toByte()
    return r.copy(gray=flat)
}

private fun canonical(value:String):String=Normalizer.normalize(value.trim(),Normalizer.Form.NFC).let {
    if(it.any(Char::isDigit))it else it.lowercase()
}
private fun wordLike(s:String):Boolean {
    if(s.length !in 1..160 || s.any{it.isISOControl()})return false
    if(s=="№")return true
    val alnum=s.count{it.isLetterOrDigit()}
    if(alnum==0 || alnum*2<s.length)return false
    val letters=s.filter{it.isLetter()}
    val latin=letters.any{Character.UnicodeScript.of(it.code)==Character.UnicodeScript.LATIN}
    val cyr=letters.any{Character.UnicodeScript.of(it.code)==Character.UnicodeScript.CYRILLIC}
    if(latin && cyr && s.none{it.isDigit()})return false
    return !Regex("([^\\p{L}\\p{N}])\\1{2,}").containsMatchIn(s)
}
private fun intersection(a:Box,b:Box):Float {
    val shared=(minOf(a.right,b.right)-maxOf(a.left,b.left)).coerceAtLeast(0f)*(minOf(a.bottom,b.bottom)-maxOf(a.top,b.top)).coerceAtLeast(0f)
    return shared/maxOf(1f,minOf(a.width*a.height,b.width*b.height))
}
private fun credible(atom:Atom):Boolean=atom.confidence.isFinite()&&atom.box.width>0&&atom.box.height>0&&
    listOf(atom.box.left,atom.box.top,atom.box.right,atom.box.bottom).all{it.isFinite()}&&wordLike(atom.text)

/** The same model can make the same mistake twice. Agreement is a draft admission policy,
 * never evidence that a document is authentic, complete, or correctly transcribed. */
fun verifyPrintedReading(raw:AtomLayer,clean:AtomLayer?):PrintedReading = verifyPrintedReadings(raw,listOfNotNull(clean))

fun verifyPrintedReadings(raw:AtomLayer,clean:List<AtomLayer>):PrintedReading {
    data class Seen(val atom:Atom,val pass:Int,val index:Int)
    data class Choice(val item:Seen,val votes:List<Seen>,val score:Float)
    val sources=(listOf(raw)+clean).take(4)
    // Do not turn a huge or malformed OCR result into an unbounded matching job.
    if(sources.any{it.atoms.size>4000}){
        return PrintedReading(AtomLayer(emptyList(),transform=raw.transform,incomplete=raw.incomplete,turn=raw.turn),
            raw.atoms.take(20000).filter{it.text.isNotBlank()}.map{PrintReview(it.text,it.box,"page-budget",it.confidence)})
    }
    val all=sources.flatMapIndexed{pass,layer->layer.atoms.mapIndexed{index,a->Seen(a,pass,index)}}
    val valid=all.filter{credible(it.atom)}
    val byToken=valid.groupBy{canonical(it.atom.text)}
    fun samePlace(a:Atom,b:Atom)=a.page==b.page && intersection(a.box,b.box)>=0.55f &&
        abs(a.box.centerY-b.box.centerY)<=maxOf(a.box.height,b.box.height)*0.45f
    val choices=valid.mapNotNull{item->
        val a=item.atom
        val matched=byToken.getValue(canonical(a.text)).filter{samePlace(a,it.atom)}
            .groupBy{it.pass}.values.mapNotNull{it.maxByOrNull{v->v.atom.confidence}}
            .sortedByDescending{it.atom.confidence}
        if(matched.size<2 || matched.none{it.pass>0})return@mapNotNull null
        val high=matched[0].atom.confidence;val second=matched[1].atom.confidence
        if(second<0.65f || high<0.85f)return@mapNotNull null
        Choice(item,matched,high+second+0.1f*matched.size)
    }.sortedByDescending{it.score}
    val chosen=mutableListOf<Choice>()
    val used=HashSet<Pair<Int,Int>>()
    for(c in choices){
        if((c.item.pass to c.item.index) in used)continue
        val a=c.item.atom
        if(chosen.any{samePlace(a,it.item.atom)})continue
        if(choices.any{other->other.score>=c.score-0.06f && canonical(other.item.atom.text)!=canonical(a.text) && samePlace(a,other.item.atom)})continue
        chosen+=c;c.votes.forEach{used+=it.pass to it.index}
    }
    val final=chosen.filter{c->
        val a=c.item.atom
        a.text.length!=1 || !a.text[0].isLetter() || chosen.any{v->v!==c && v.item.atom.text.length>=2 &&
            abs(v.item.atom.box.centerY-a.box.centerY)<=a.box.height*0.5f &&
            abs(v.item.atom.box.centerX-a.box.centerX)<=maxOf(a.box.height*5,v.item.atom.box.width)}
    }
    val supported=final.flatMap{it.votes}.map{it.pass to it.index}.toSet()
    val accepted=final.mapIndexed{i,c->
        val chosenWord=c.votes.maxByOrNull{it.atom.confidence}!!.atom
        chosenWord.copy(id="verified-$i",confidence=c.votes.sortedByDescending{it.atom.confidence}[1].atom.confidence)
    }
    val review=all.filter{(it.pass to it.index) !in supported && it.atom.text.isNotBlank()}.map{
        val a=it.atom;PrintReview(a.text,a.box,if(!credible(a))"non-text" else "not-confirmed",a.confidence)
    }.distinctBy{listOf(it.text,it.box.left.toInt(),it.box.top.toInt(),it.box.right.toInt(),it.box.bottom.toInt())}
    return PrintedReading(AtomLayer(accepted,transform=raw.transform,incomplete=raw.incomplete,turn=raw.turn),review)
}
