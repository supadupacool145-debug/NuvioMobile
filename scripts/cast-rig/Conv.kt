import com.nuvio.app.features.player.cast.*
import com.nuvio.app.features.player.cast.convert.*
import java.io.*
class FS(val f:File):ByteSource{ override val length=f.length(); override fun open(position:Long):InputStream=FileInputStream(f).also{it.channel.position(position)} }
fun all(n:String,fmt:String,out:String){ val c=HlsConverter(FS(File(n)),File("/tmp/rig/ctmp"),emptyList(),CastAudioTranscoder::create); val k=c.mediaPlaylist(fmt).lines().count{it.endsWith(".$fmt")}; File(out).outputStream().use{o-> if(fmt=="m4s")o.write(c.initSegment()); repeat(k){o.write(c.segment(it,fmt).readBytes())}}; println("$n $fmt ${c.description}"); c.close() }
fun main(){ for(n in listOf("h264_aac","l_xiph","l_ebml","l_fixed","l_strip","subs")) { all("/tmp/cv/$n.mkv","ts","/tmp/rig/o_$n.ts") }; all("/tmp/cv/h264_aac.mkv","m4s","/tmp/rig/o_h264.mp4"); all("/tmp/cv/hevc_aac.mkv","m4s","/tmp/rig/o_hevc.mp4")
 // sound: every fake packet is 1024 samples; the AAC must cover the film whatever the decoder does
 fun tr(broken:(Long)->Boolean,times:LongRange,skip:(Long)->Boolean={false}):Pair<Long,Long>{ android.media.MediaCodec.broken=broken; val t=CastAudioTranscoder.create(AudioTrackInfo("A_AC3",ByteArray(0),48000,2))!!; var last=0L; var n=0L; var prev=-1L; for(i in times){ if(skip(i)) continue; t.convert(ByteArray(100),i*1024*1000000/48000).forEach{ if(prev>=0) check(it.position==prev+1024); prev=it.position; last=it.position; n++ } }; t.finish(); t.close(); android.media.MediaCodec.broken={false}; return last to n }
 val end=20000L*1024; fun ok(n:String,p:Pair<Long,Long>)=println((if(end-p.first<48000*2)"PASS" else "FAIL")+" sound $n: reaches ${p.first/48000}s of ${end/48000}s, ${p.second} pieces")
 ok("normal",tr({false},0..20000L)); ok("decoder dies at 60s",tr({it>60_000_000},0..20000L)); ok("never works",tr({true},0..20000L)); ok("50s hole",tr({false},0..20000L){it in 5000..7400}); ok("one bad packet in 300",tr({(it/21333)%300==7L},0..20000L))
 println("codecs left ${android.media.MediaCodec.live.get()}")
 // PCM and a wrong first track
 for(n in listOf("pcm16","pcm24","pcmbe","mixed","nosound")) { all("/tmp/rig/$n.mkv","ts","/tmp/rig/o_$n.ts") }
 // damage in many places
 val r=java.util.Random(1); val good=File("/tmp/cv/h264_aac.mkv").readBytes(); var thrown=HashMap<String,Int>(); var made=0; var lost=0
 repeat(150){ t-> val b=good.copyOf(if(t%5==0) 100+r.nextInt(good.size-100) else good.size); repeat(1+r.nextInt(6)){ val at=if(t%3==0) r.nextInt(20000) else r.nextInt(b.size); val l=1+r.nextInt(if(t%2==0) 4 else 60000); for(k in at until minOf(b.size,at+l)) b[k]=r.nextInt().toByte() }; val f=File("/tmp/rig/bad.mkv"); f.writeBytes(b)
  try{ val c=HlsConverter(FS(f),File("/tmp/rig/ctmp"),emptyList(),CastAudioTranscoder::create); c.masterPlaylist("ts"); val k=c.mediaPlaylist("ts").lines().count{it.endsWith(".ts")}; for(i in 0 until k) try{ c.segment(i,"ts"); made++ }catch(e:Exception){ lost++; if(e !is IOException) println("ODD in segment ${e}") }; c.close() }catch(e:Throwable){ if(e !is IOException) println("ODD in opening $e"); thrown.merge(e.javaClass.simpleName,1,Int::plus) } }
 println("damaged files: refused $thrown, pieces made $made, lost $lost, codecs left ${android.media.MediaCodec.live.get()}, threads ${Thread.getAllStackTraces().keys.count{it.name.startsWith("cast-")}}"); System.exit(0) }
