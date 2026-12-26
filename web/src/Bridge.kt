@file:OptIn(ExperimentalJsExport::class)
package com.ling.iwaraflow

import kotlin.math.pow
import kotlin.js.Date
import kotlin.js.json

internal typealias Random = kotlin.random.Random
internal val han = Regex("\\p{Script=Han}")
internal object QueryTranslator {
    val aliases = mutableMapOf<String,List<String>>()
    fun cached(term:String, precision:Boolean, raw:String) = aliases[term]
}
@JsExport fun alias(term:String, translated:String) { QueryTranslator.aliases[term]=listOf(term,translated) }
internal fun clock() = Date.now().toLong()
private fun nowMs() = clock()
internal class Cache<T>(private val capacity:Int): LinkedHashMap<String,T>() {
    override fun get(key:String):T? {
        val value=super.remove(key)?:return null
        super.put(key,value)
        return value
    }
    override fun put(key:String, value:T):T? {
        val old=super.put(key,value)
        if(size>capacity) remove(keys.first())
        return old
    }
}
internal data class LocalDate(val year:Int,val day:Int) {
    companion object {
        fun from(ms:Long): LocalDate {
            val d=Date(ms.toDouble())
            return of(d.getFullYear(),d.getMonth()+1,d.getDate())
        }
        fun of(y:Int,m:Int,d:Int)=LocalDate(y,(Date.UTC(y,m-1,d)/86400000).toInt())
    }
}
private fun monthsToSample(): List<String> {
    val d=Date()
    return (0..1).map { Date(Date.UTC(d.getUTCFullYear(),d.getUTCMonth()-it,1)).toISOString().take(7) }
}
internal fun String.format(n:Double) = replace("%.2f",n.asDynamic().toFixed(2) as String)
    .replace("%.0f%%",(n.asDynamic().toFixed(0) as String)+"%")
internal object UiText {
    fun text(key:String, fallback:String, value:String="") = fallback.replace("%1\$s",value)
}
private fun strings(value:dynamic) = (value as Array<String>).toList()
private fun video(v:dynamic) = VideoItem(v.id,v.title,v.author,strings(v.tags),v.likes,v.views,
    (v.createdAt as Double).toLong(),v.liked==true,authorId=v.authorId,authorUsername=v.username?:"",description=v.description)
private fun videos(values:dynamic)=(values as Array<dynamic>).map(::video)
private fun obj(map:Map<String,Double>):dynamic {
    val result=js("Object.create(null)")
    map.forEach { (key,value) -> result[key]=value }
    return result
}
private fun data(o:dynamic)= (js("Object.entries(o)") as Array<Array<dynamic>>)
private class Row(val v:dynamic){
    fun getLong(i:Int)=(v.at as Double).toLong()
    fun getDouble(i:Int)=v.weight as Double
    fun getString(i:Int):String=when(i){
        0->v.author;1->v.tags.join("\t");4->v.authorId;5->v.action;6->v.id
        7->v.title.join("\t");else->v.body.join("\t")
    }
}
private fun splitTags(s:String)=s.split('\t').filter { it.isNotBlank() }
private data class Mutes(val authors:Set<String>,val authorIds:Set<String>,val tags:Set<String>)
// SIGNALS
// LEARNING
// WATCH

@JsExport fun watch(ms:Double,duration:Double,end:Boolean,repeat:Boolean,rewind:Boolean,react:Boolean)=
    watchInterest(ms.toLong(),duration.toLong(),end,repeat,rewind,react)
@JsExport fun canonical(s:String)=SearchQuery.canonicalTag(s)
@JsExport fun search(s:String, literal:Boolean):dynamic {
    val q=if(literal) SearchQuery.literal(s) else SearchQuery.local(s)
    return json("seeds" to q.seeds.toTypedArray(), "test" to { v:dynamic,kind:String -> when(kind){
        "tags" -> q.matchesTags(strings(v.tags))
        "users" -> q.matchesAuthor(IwaraAuthor(v.id,v.name,v.username))
        else -> q.matchesTitle(v.title)
    }})
}

// The browser persists aggregate rows plus the same bounded interaction window as HistoryStore.
@JsExport fun record(state:dynamic, raw:dynamic, action:String, weight:Double):dynamic {
    val item=video(raw)
    val tags=item.tags.map(SearchQuery::canonicalTag).filter { it.isNotBlank() }.distinct()
    val at=clock()
    val features=ContentInterest.features(item)
    if(countsTowardLongTerm(action) && action!="extra") {
        fun bump(kind:String,key:String,amount:Double) {
            if(key.isBlank()) return
            val k="$kind:$key"
            val prev=state.longTerm[k]
            val result=(amount+if(prev==null)0.0 else (prev[0] as Double)*decayFactor(at-(prev[1] as Double).toLong())).coerceIn(-6.0,8.0)
            state.longTerm[k]=if(kotlin.math.abs(result)<PREFERENCE_FLOOR) null else arrayOf(result,at.toDouble())
        }
        bump("name",item.author.lowercase(),weight)
        bump("id",item.authorId,weight)
        tags.forEach { bump("tag",it,weight*TAG_SHARE/kotlin.math.sqrt(tags.size.toDouble())) }
    }
    return json("id" to item.id,"author" to item.author.lowercase(),"authorId" to item.authorId,"tags" to tags.toTypedArray(),
        "title" to features.title.toTypedArray(),"body" to features.body.toTypedArray(),
        "action" to action,"at" to at.toDouble(),"weight" to weight)
}

private fun taste(s:dynamic,applySystemAdjustments:Boolean=true): PreferenceProfile {
    val now=clock()
    val author=HashMap<String,Double>()
    val authorIds=HashMap<String,Double>()
    val tags=HashMap<String,Double>()
    val positiveTags=HashMap<String,Double>()
    val videos=HashMap<String,Double>()
    data(s.longTerm).forEach { (key,v) ->
        if(v!=null) {
            val k=key as String
            val target=when(k.substringBefore(':')){"name"->author; "id"->authorIds;else->tags}
            val w=(v[0] as Double).coerceIn(-6.0,8.0)*decayFactor(now-(v[1] as Double).toLong())
            target[k.substringAfter(':')]=w
        }
    }
    data(s.extra).map { it[1] }.sortedByDescending { it.at as Double }.take(PROFILE_ROWS).forEach { row ->
        val w=.25*decayFactor(now-(row.at as Double).toLong())
        val name=row.author as String
        val id=row.authorId as String
        if(name.isNotBlank())author[name]=(author[name]?:0.0)+w
        if(id.isNotBlank())authorIds[id]=(authorIds[id]?:0.0)+w
        val selected=strings(row.tags)
        selected.forEach { t ->
            val amount=w*TAG_SHARE/kotlin.math.sqrt(selected.size.toDouble())
            tags[t]=(tags[t]?:0.0)+amount
            positiveTags[t]=((positiveTags[t]?:0.0)+amount).coerceAtMost(8.0)
        }
    }
    val specificity=TagSpecificity()
    val authorSkips=HashMap<String,Double>()
    val authorIdSkips=HashMap<String,Double>()
    val tagSkips=HashMap<String,Double>()
    val muted=Mutes(strings(s.names).toSet(),strings(s.authors).toSet(),strings(s.blocked).toSet())
    val textLearning=ContentInterest.Learning()
    val events=(s.events as Array<dynamic>)
    fun tagEvidence(): InterestEvidence {
        val result=InterestEvidence()
        events.filter { it.weight>0 && it.action!=ACTION_SEARCH }.take(PROFILE_ROWS).forEach { v ->
            result.observe(v.id,(v.authorId as String).ifBlank{v.author as String},strings(v.tags))
        }
        return result
    }
    fun systemTagMultipliers()=data(s.multipliers).associate { (k,v)->(k as String) to (v as Double) }
    fun manualTagPreferences()=data(s.manual).associate { (k,v)->(k as String) to (v as Int) }
    for (c in events.take(PROFILE_ROWS).map(::Row)) {
        // WINDOW
    }
    // PROFILE
}
@JsExport fun interests(s:dynamic):dynamic = obj(taste(s,false).tagWeights)
private fun learn(s:dynamic):Map<String,Double>{
    val stats=(s.shown as Array<dynamic>).take(METRICS_ROWS).flatMap { row->
        strings(row.sources).map { it to (row.skip==true) }
    }.groupBy { it.first }.map { (k,v)-> SourceStat(k,v.size,v.count { it.second }.toDouble()/v.size,0L) }
    // WEIGHTS
}

// CONSTANTS
private val random=Random()
private var loggedInSession=false
private var sampledPages=emptyList<Int>()
private var recallNote=""
private val depthCeiling=mutableMapOf<String,Int>()
private var monthFilterSupported=true
private var learnedWeights=emptyMap<String,Double>()
private fun learnedWeight(label:String)=learnedWeights[label]?:1.0
private val ranker=RecommendationRanker()
@JsExport fun eligible(v:dynamic)=!ranker.profile.isMuted(video(v))
private val profile get()=ranker.profile
// SAMPLING
private val merged=linkedMapOf<String,RecommendationCandidate>()
private val subscribed=mutableSetOf<String>()
private var pending=emptyList<PageRequest>()
@JsExport fun start(state:dynamic,logged:Boolean,every:Int):Int {
    loggedInSession=logged
    learnedWeights=learn(state)
    ranker.profile=taste(state)
    ranker.startGeneration()
    ranker.classicsEvery=every
    merged.clear()
    subscribed.clear()
    // CLASSIC
    return page
}
@JsExport fun plan(round:Int):dynamic {
    pending=requestsFor(round)
    return pending.map { json("sort" to it.sort,"page" to it.page,"month" to it.month,"order" to it.tagSort) }.toTypedArray()
}
@JsExport fun merge(round:Int, pages:dynamic) {
    pending.forEachIndexed { index, request ->
        val page=pages[index]?:return@forEachIndexed
        val response=VideoListPage(videos(page.items),page.total)
        listOf(request).forEach {
            // MERGE
        }
    }
}
private fun details(items:List<VideoItem>)=items.map {
    val candidate=ranker.candidateFor(it.id)
    json("id" to it.id,"reason" to ranker.reasonFor(it.id),"sources" to candidate?.sources?.toTypedArray(),
        "classic" to candidate?.classic,"explore" to candidate?.exploration)
}.toTypedArray()
@JsExport fun explain(id:String)=ranker.explain(id)
@JsExport fun finish(skip:Boolean,seenIds:dynamic,savedIds:dynamic,following:dynamic,classic:dynamic,round:Int,previousSize:Int = -1,hasTime:Boolean = true):dynamic {
    val ranked=ranker.rank(merged)
    val seen=strings(seenIds).toSet()
    val saved=strings(savedIds).toSet()
    val (liked,rest)=ranked.partition { it.liked || it.id in saved }
    val (watched,fresh)=rest.partition { it.id in seen }
    val refill=skip && round<MAX_EXTRA_ROUNDS && (fresh.size<MIN_FRESH_CANDIDATES || (round==0 && needsPersonalizedRefill(merged,fresh)))
    if(refill && merged.size>previousSize && hasTime)return json("refill" to true,"size" to merged.size,"fresh" to fresh.size)
    val result=when {
        !skip->ranked
        fresh.size>=MIN_FRESH_CANDIDATES -> fresh
        fresh.isNotEmpty() || watched.isNotEmpty() -> fresh+watched
        else -> fresh+watched+liked
    }
    val cutoff=clock()-CLASSIC_MIN_AGE_MS
    val classics=videos(classic).filter { (it.createdAt<=0L||it.createdAt<cutoff) && !it.liked && it.id !in saved && !(skip && it.id in seen) }
    return json("refill" to false,"size" to merged.size,"items" to details(ranker.assemble(result,subscribed,strings(following).toSet(),classics)))
}
@JsExport fun rerank(state:dynamic,items:dynamic):dynamic=details(ranker.rerank(videos(items),taste(state),clock()))
