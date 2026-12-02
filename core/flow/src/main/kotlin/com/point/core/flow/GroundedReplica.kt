package com.point.core.flow

import kotlin.math.abs

/** Project the same grounded readings used by the data parser into the editable page.
 * Unaddressed guesses, unknown IDs, conflicts, and ambiguous multiline replacements cannot
 * overwrite the positioned OCR. This does not change the original knowledge layer. */
internal fun groundedReplicaLayer(layer:AtomLayer,answers:List<LayoutAnswer>):AtomLayer {
    if(answers.isEmpty())return layer
    val known=layer.atoms.associateBy{it.id}
    data class Vote(val ids:Set<String>,val text:String,val model:Int)
    val votes=mutableListOf<Vote>()
    for((model,answer) in answers.withIndex()){
        fun record(value:CellAnswer?) {
            val addressed=value as? CellAnswer.Ids ?: return
            val ids=addressed.ids.toSet()
            if(ids.isEmpty() || ids.size!=addressed.ids.size || ids.any{it !in known})return
            val resolved=layer.resolveCells(listOf(listOf(addressed))).rows.singleOrNull()?.singleOrNull()?.trim().orEmpty()
            if(resolved.isBlank() || resolved.contains('⚠') || resolved.length>4000)return
            votes+=Vote(ids,resolved,model)
        }
        answer.blocks.filter{it.role!=BlockRole.CHROME && it.role!=BlockRole.UNREAD}.forEach { block ->
            record(block.label)
            when(val content=block.content){
                is BlockContent.Text->record(content.cell)
                is BlockContent.Grid->content.cells.flatten().forEach(::record)
            }
        }
    }
    val groups=votes.groupBy{it.ids}
    val removed=HashSet<String>()
    val additions=mutableListOf<Atom>()
    for((ids,group) in groups.entries.sortedByDescending{it.value.map{v->v.model}.distinct().size}){
        if(ids.any{it in removed})continue
        val readings=group.map{it.text}.distinct()
        if(readings.size!=1)continue
        val text=readings.single()
        val words=ids.mapNotNull{known[it]}.sortedWith(compareBy<Atom>{it.box.centerY}.thenBy{it.box.left})
        if(words.isEmpty() || words.map{it.page}.distinct().size!=1)continue
        val lines=layer.lines(words)
        val old=lines.flatten().joinToString(" "){it.text}
        fun normalize(s:String)=s.replace(Regex("\\s+")," ").trim()
        if(normalize(old)==normalize(text))continue
        // If different model address sets overlap, neither may claim the same source twice.
        if(votes.any{v->v.ids!=ids && v.ids.any{it in ids}})continue
        val modelCount=group.map{it.model}.distinct().size
        val corrected=text.split(Regex("\\s+")).filter{it.isNotBlank()}
        val ordered=lines.flatten()
        val replacement=when {
            ordered.size==corrected.size->ordered.zip(corrected).map{(a,t)->a.copy(text=t,
                confidence=if(modelCount>=2)minOf(a.confidence,0.90f) else minOf(a.confidence,0.74f))}
            lines.size==1->listOf(ordered.first().copy(text=text,box=ordered.map{it.box}.reduce(Box::union),
                confidence=if(modelCount>=2)0.85f else 0.74f))
            else->emptyList()
        }
        if(replacement.isEmpty())continue
        removed+=ids;additions+=replacement
    }
    if(additions.isEmpty())return layer
    return AtomLayer(layer.atoms.filterNot{it.id in removed}+additions,transform=layer.transform,
        incomplete=layer.incomplete,turn=layer.turn)
}
