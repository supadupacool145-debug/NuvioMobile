package androidx.media3.decoder.ffmpeg
class AudioSyncFfmpegDecoder(f: androidx.media3.common.Format){ val channelCount=2; val sampleRate=48000; fun queue(d:ByteArray,t:Long)=true; fun drain(f:(java.nio.ByteBuffer,Long)->Unit){}; fun release(){}; companion object { fun supports(s:String)=false } }
