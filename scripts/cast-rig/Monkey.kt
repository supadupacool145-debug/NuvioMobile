import com.nuvio.app.features.player.cast.*
import java.io.*
import java.net.*
fun main(a:Array<String>){ val me=NetworkInterface.getNetworkInterfaces().toList().flatMap{it.inetAddresses.toList()}.first{it is Inet4Address&&!it.isLoopbackAddress}
 val cache=File("/tmp/rig/mc${a[0]}").apply{deleteRecursively();mkdirs()}; ctx=android.content.Context(cache); ctx.put(android.net.ConnectivityManager::class.java,android.net.ConnectivityManager(me)); ctx.put(android.net.wifi.WifiManager::class.java,android.net.wifi.WifiManager()); val pow=android.os.PowerManager(); ctx.put(android.os.PowerManager::class.java,pow)
 Thread.setDefaultUncaughtExceptionHandler{t,e-> println("CRASH $t $e"); rig.D.crashes+=e}; Host.start(); Tv.main{M.initialize(ctx)}; val r=java.util.Random(a[0].toLong()); var bad=0; var actions=0
 repeat(6){ round-> start(Host.url("m$round.mkv")); var want=true; var drops=0; val did=ArrayList<String>()
  repeat(14){ actions++; when(r.nextInt(9)){ 0,1->{Tv.main{M.seekBy(if(r.nextBoolean())10000 else -10000)};did+="skip"} 2->{val p=r.nextInt(500)*1000L;Tv.main{M.seekTo(p)};did+="jump $p"} 3->{want=false;Tv.main{M.pause()};did+="pause"} 4->{want=true;Tv.main{M.resume()};did+="play"} 5->{val i=r.nextInt(9);Tv.main{M.setSubtitle(if(i==0) null else Host.url("sub$i.srt"))};did+="sub $i"} 6->{ if(drops++<2){ Tv.app?.let{x->Tv.main{x.end(15)}}; did+="drop" } } 7->{Host.stall=true;Thread.sleep(r.nextInt(3000).toLong());Host.stall=false;did+="stall"} 8->Tv.ignoreResume=r.nextBoolean() }; Thread.sleep(r.nextInt(2500).toLong()) }
  Host.stall=false
  // after pressing play the film must run, wherever all that ended
  Thread.sleep(1500); if(!want){ Thread.sleep(6000); if(Tv.state() in listOf("playing","buffering")){bad++; println("BAD plays although paused: $did ${Tv.log.toList().takeLast(8)}")}; Tv.main{M.resume()} }
  if(!waitFor(60000){Tv.state()=="playing"}){bad++; println("BAD does not play (${Tv.state()}, failed=${Tv.main{M.failed.value}}): $did ${Tv.log.toList().takeLast(8)}")}
  Tv.main{ M.onPlayerClosed(); Tv.app?.end(0) }; Thread.sleep(700); reset() }
 Thread.sleep(3000); println("seed ${a[0]}: $actions actions, bad $bad, crashes ${rig.D.crashes.size}, folders ${File(cache,"cast").list().orEmpty().size}, codecs ${android.media.MediaCodec.live.get()}, threads ${Thread.getAllStackTraces().keys.count{it.name.startsWith("cast-")}}, awake ${pow.lock?.isHeld}"); System.exit(0) }
