@file:Suppress("unused","UNUSED_PARAMETER")
package android.media
import java.nio.*
object AudioFormat { const val ENCODING_PCM_FLOAT=4 }
class MediaCodecInfo { object CodecProfileLevel { const val AACObjectLC=2 } }
class MediaFormat { val m=HashMap<String,Any>(); fun setInteger(k:String,v:Int){m[k]=v}; fun getInteger(k:String)=m[k] as Int; fun containsKey(k:String)=k in m; fun setByteBuffer(k:String,b:ByteBuffer){}
 companion object { const val KEY_CHANNEL_COUNT="ch"; const val KEY_SAMPLE_RATE="sr"; const val KEY_PCM_ENCODING="pe"; const val MIMETYPE_AUDIO_AAC="audio/mp4a-latm"; const val KEY_AAC_PROFILE="p"; const val KEY_BIT_RATE="b"; const val KEY_MAX_INPUT_SIZE="mi"; const val KEY_ENCODER_DELAY="ed"
  fun createAudioFormat(m:String,r:Int,c:Int)=MediaFormat().apply{ setInteger("sr",r); setInteger("ch",c) } } }
/** Decoder: every packet becomes 1024 samples of a constant. Encoder: every 1024 samples become a small packet. */
class MediaCodec(val enc:Boolean){ class BufferInfo { var offset=0; var size=0; var flags=0; var presentationTimeUs=0L }
 class O(val b:ByteArray,val pts:Long,val flags:Int); val name="fake.android"; var outputFormat=MediaFormat(); private val q=java.util.ArrayDeque<O>(); private val ib=ByteBuffer.allocate(16384); private var pend=0; private var told=false; private var cur:O?=null; var rel=false
 fun configure(f:MediaFormat,a:Any?,b:Any?,i:Int){outputFormat=f}; fun start(){}
 fun release(){ if(!rel){rel=true; live.decrementAndGet()} }
 fun dequeueInputBuffer(t:Long)= if(rel) error("released") else 0
 fun getInputBuffer(i:Int):ByteBuffer?=ib
 fun queueInputBuffer(i:Int,o:Int,s:Int,pts:Long,f:Int){ if(rel) error("released"); if(!enc && broken(pts)) throw IllegalStateException("damaged"); if(enc){ pend+=s/4; samples+=s/4; while(pend>=1024){pend-=1024; q+=O(ByteArray(12),pts,0)} } else if(s>0){ val b=ByteBuffer.allocate(1024*2*outputFormat.getInteger("ch")).order(ByteOrder.nativeOrder()); while(b.hasRemaining()) b.putShort(8000); q+=O(b.array(),pts,0) }; if(f and 4!=0) q+=O(ByteArray(0),pts,4) }
 fun dequeueOutputBuffer(info:BufferInfo,t:Long):Int { if(rel) error("released"); if(!told){told=true; return -2}; val o=q.poll()?:return -1; cur=o; info.offset=0; info.size=o.b.size; info.flags=o.flags; info.presentationTimeUs=o.pts; return 0 }
 fun getOutputBuffer(i:Int):ByteBuffer?=ByteBuffer.wrap(cur!!.b); fun releaseOutputBuffer(i:Int,b:Boolean){}
 companion object { const val INFO_OUTPUT_FORMAT_CHANGED=-2; const val INFO_TRY_AGAIN_LATER=-1; const val BUFFER_FLAG_END_OF_STREAM=4; const val BUFFER_FLAG_CODEC_CONFIG=2; const val CONFIGURE_FLAG_ENCODE=1
  val live=java.util.concurrent.atomic.AtomicInteger(); var samples=0L; var broken:(Long)->Boolean={false}
  fun createDecoderByType(s:String)=MediaCodec(false).also{live.incrementAndGet()}; fun createEncoderByType(s:String)=MediaCodec(true).also{live.incrementAndGet()} } }
