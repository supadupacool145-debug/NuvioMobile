import com.google.android.gms.cast.*
import com.google.android.gms.cast.framework.*
import com.google.android.gms.cast.framework.media.*
import androidx.mediarouter.media.MediaRouter
import rig.MainThread
import java.net.*
import java.util.concurrent.*
/** Behaves like a Cast receiver: fetches the real playlist and segments from the phone over HTTP and plays them at [speed]. */
object Tv { @Volatile var speed=1.0; @Volatile var closesAfterPauseMs=Long.MAX_VALUE; @Volatile var ignoreResume=false; @Volatile var refuses:(String)->Boolean={false}; @Volatile var dead=false; @Volatile var failNextLoad=0
 val log=ConcurrentLinkedQueue<String>(); val fetched=ConcurrentLinkedQueue<String>(); var loads=0; var app:App?=null; @Volatile var subsShown:String?=null
 fun on(f:()->Unit){ MainThread.pool.execute{ try{f()}catch(e:Throwable){e.printStackTrace(); rig.D.crashes+=e} } }
 fun later(ms:Long,f:()->Unit){ MainThread.pool.schedule({ try{f()}catch(e:Throwable){e.printStackTrace(); rig.D.crashes+=e} },ms,TimeUnit.MILLISECONDS) }
 fun <T> main(f:()->T):T=MainThread.pool.submit(Callable{f()}).get()
 val sm get()=CastContext.it.sessionManager
 class App: TvApi { override var status:MediaStatus?=null; override var info:MediaInfo?=null; override var duration=0L; var pos=0.0; override val position get()=pos.toLong(); val session=CastSession(RemoteMediaClient(this)); val clients get()=session.remoteMediaClient!!; @Volatile var gen=0; var pausedAt=0L; @Volatile var closed=false
  fun set(s:Int,r:Int=0){ if(closed) return; if(s==3 && status?.playerState!=3) pausedAt=System.nanoTime(); status=MediaStatus(s,r,null); clients.callbacks.toList().forEach{it.onStatusUpdated()} }
  override fun load(d:MediaLoadRequestData,p:PendingResult){ loads++; val g=++gen; info=d.info; log+="load autoplay=${d.autoplay} at=${d.at} ${d.info.contentId.substringAfterLast('/')}"
   if(failNextLoad>0){ failNextLoad--; later(200){p.done(2100)}; return }
   set(5); Thread{ try { if(refuses(d.info.contentId)) throw Exception("refused"); val m=segs(d.info); Thread.sleep(400); on{ if(g!=gen||closed){p.done(2103);return@on}; info!!.mediaTracks=m.tr; duration=(m.d.sum()*1000).toLong(); pos=d.at.toDouble(); set(if(d.autoplay)4 else 3); want=d.autoplay; p.done(0); run(g,m) } }catch(e:Throwable){ on{ if(g==gen){ set(1,4); p.done(2100)} } } }.apply{isDaemon=true}.start() }
  @Volatile var want=false
  class M(val base:String,val u:List<String>,val d:List<Double>,val tr:List<MediaTrack>)
  fun get(u:String,t:Int=30000):ByteArray{ val c=URL(u).openConnection(Proxy.NO_PROXY) as HttpURLConnection; c.connectTimeout=3000; c.readTimeout=t; val b=c.inputStream.use{it.readBytes()}; fetched+=u.substringAfterLast('/'); return b }
  fun segs(i:MediaInfo):M{ if(!i.contentId.contains("m3u8")) { get(i.contentId); return M("",emptyList(),listOf(600.0),emptyList()) }
   val base=i.contentId.substringBeforeLast('/')+"/"; val ma=String(get(i.contentId)).lines(); val me=String(get(base+ma.last{it.isNotBlank()})).lines()
   val names=ma.filter{it.startsWith("#EXT-X-MEDIA")}.map{it.substringAfter("NAME=\"").substringBefore('"')}
   return M(base,me.filter{it.isNotBlank()&&!it.startsWith("#")},me.filter{it.startsWith("#EXTINF")}.map{it.substringAfter(':').substringBefore(',').toDouble()},names.mapIndexed{k,n->MediaTrack(100L+k,1,n,null)}) }
  @Volatile var buffered=ConcurrentHashMap.newKeySet<Int>()
  fun run(g:Int,m:M){ buffered.clear(); val starts=m.d.runningFold(0.0){a,b->a+b}
   fun at(t:Double)=starts.indexOfLast{it<=t/1000}.coerceIn(0,m.d.lastIndex)
   Thread{ var fails=0; while(g==gen&&!closed&&!dead){ if(m.u.isEmpty()) break; val c=at(pos); val n=(c..minOf(c+3,m.u.lastIndex)).firstOrNull{it !in buffered}; if(n==null){Thread.sleep(20);continue}
     try{ get(m.base+m.u[n],20000); buffered+=n; fails=0 }catch(e:Exception){ if(at(pos)>n||at(pos)+3<n) continue; fails++; if(fails>=4){ on{ if(g==gen){ log+="TV gave up on ${m.u[n]}: ${e.message}"; set(1,4) } }; break }; Thread.sleep(1000) } } }.apply{isDaemon=true}.start()
   fun tick(){ if(g!=gen||closed) return; val c=at(pos); val ok=m.u.isEmpty()||c in buffered; val s=status?.playerState; if(s==1) return
     if(want){ if(ok){ if(s!=2) set(2); pos+=100*speed; if(pos>=duration){ pos=duration.toDouble(); set(1,1); return } } else if(s!=4) set(4) } else { if(s!=3) set(3); if((System.nanoTime()-pausedAt)/1_000_000>closesAfterPauseMs){ end(2055); return } }
     later(100,::tick) }
   later(100,::tick) }
  override fun play(){ log+="play"; want=true }; override fun pause(){ log+="pause"; want=false; if(status?.playerState !in listOf(null,1)) set(3) }
  override fun stop(){ log+="stop"; gen++; set(1,2) }
  override fun seek(o:MediaSeekOptions,p:PendingResult){ log+="seek ${o.position} resume=${o.resume}"; pos=o.position.toDouble(); if(!ignoreResume) when(o.resume){1->want=true;2->want=false}; later(100){p.done(0)} }
  override fun tracks(l:LongArray,p:PendingResult){ if(failTracks>0){failTracks--; later(100){p.done(2100)}; return}; subsShown=info?.mediaTracks?.firstOrNull{it.id in l}?.name; log+="subs $subsShown"; later(100){p.done(0)} }
  override fun status(p:PendingResult){ later(100){p.done(0)} }
  fun end(code:Int){ if(closed) return; closed=true; gen++; log+="TV app closed $code"; app=null; sm.currentCastSession=null; MediaRouter.it.selectedRoute=MediaRouter.it.default; sm.listeners.toList().forEach{it.onSessionEnded(session,code)} } }
 @Volatile var failTracks=0
 fun connect(){ MediaRouter.it.onSelect={ r-> if(r.id=="tv" && !dead) later(300){ if(app==null){ val a=App(); app=a; sm.currentCastSession=a.session; sm.listeners.toList().forEach{it.onSessionStarted(a.session,"s")} } } }; on{ MediaRouter.it.selectRoute(MediaRouter.it.tv) }; Thread.sleep(700) }
 fun state()=when(app?.status?.playerState){null->"closed";1->"idle";2->"playing";3->"paused";4->"buffering";5->"loading";else->"?"} }
