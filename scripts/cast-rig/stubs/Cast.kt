@file:Suppress("unused","UNUSED_PARAMETER")
package com.google.android.gms.cast
import com.google.android.gms.common.images.WebImage
object CastMediaControlIntent { const val DEFAULT_MEDIA_RECEIVER_APPLICATION_ID="CC1AD845"; fun categoryForCast(s:String)=s }
object CastStatusCodes { const val SUCCESS=0; const val NETWORK_ERROR=7; const val TIMEOUT=15; const val INTERRUPTED=14; const val DEVICE_CONNECTION_SUSPENDED=2016 }
object HlsSegmentFormat { const val FMP4="fmp4"; const val TS="ts" }
object HlsVideoSegmentFormat { const val FMP4="fmp4"; const val MPEG2_TS="mpeg2_ts" }
class MediaTrack(val id:Long,val type:Int,val name:String?,val contentId:String?){ class Builder(val id:Long,val type:Int){ var n:String?=null; var c:String?=null; fun setSubtype(i:Int)=this; fun setContentId(s:String)=apply{c=s}; fun setContentType(s:String)=this; fun setName(s:String)=apply{n=s}; fun setLanguage(s:String)=this; fun build()=MediaTrack(id,type,n,c) }
 companion object { const val TYPE_TEXT=1; const val TYPE_AUDIO=2; const val TYPE_VIDEO=3; const val SUBTYPE_SUBTITLES=1 } }
class MediaMetadata(t:Int){ fun putString(k:String,v:String){}; fun addImage(i:WebImage){}; companion object { const val MEDIA_TYPE_MOVIE=1; const val KEY_TITLE="t"; const val KEY_SUBTITLE="s" } }
class TextTrackStyle { var foregroundColor=0; var backgroundColor=0; var edgeType=0; var edgeColor=0; companion object { const val EDGE_TYPE_OUTLINE=1 } }
class MediaInfo(val contentId:String,val contentType:String?,var mediaTracks:List<MediaTrack>?){ class Builder(val id:String){ var ct:String?=null; var tr:List<MediaTrack>?=null
  fun setStreamType(i:Int)=this; fun setContentType(s:String)=apply{ct=s}; fun setMetadata(m:MediaMetadata)=this; fun setTextTrackStyle(t:TextTrackStyle)=this; fun setHlsSegmentFormat(s:String)=this; fun setHlsVideoSegmentFormat(s:String)=this; fun setMediaTracks(l:List<MediaTrack>)=apply{tr=l}; fun build()=MediaInfo(id,ct,tr) }
 companion object { const val STREAM_TYPE_BUFFERED=1 } }
class MediaLoadRequestData(val info:MediaInfo,val autoplay:Boolean,val at:Long,val tracks:LongArray?){ class Builder { var i:MediaInfo?=null; var a=true; var t=0L; var ids:LongArray?=null
  fun setAutoplay(b:Boolean)=apply{a=b}; fun setCurrentTime(l:Long)=apply{t=l}; fun setActiveTrackIds(l:LongArray)=apply{ids=l}; fun setMediaInfo(m:MediaInfo)=apply{i=m}; fun build()=MediaLoadRequestData(i!!,a,t,ids) } }
class MediaSeekOptions(val position:Long,val resume:Int){ class Builder { var p=0L; var r=0; fun setPosition(l:Long)=apply{p=l}; fun setResumeState(i:Int)=apply{r=i}; fun build()=MediaSeekOptions(p,r) }
 companion object { const val RESUME_STATE_UNCHANGED=0; const val RESUME_STATE_PLAY=1; const val RESUME_STATE_PAUSE=2 } }
class MediaStatus(val playerState:Int,val idleReason:Int,val activeTrackIds:LongArray?,val playbackRate:Double=1.0){ companion object { const val PLAYER_STATE_UNKNOWN=0; const val PLAYER_STATE_IDLE=1; const val PLAYER_STATE_PLAYING=2; const val PLAYER_STATE_PAUSED=3; const val PLAYER_STATE_BUFFERING=4; const val PLAYER_STATE_LOADING=5
  const val IDLE_REASON_NONE=0; const val IDLE_REASON_FINISHED=1; const val IDLE_REASON_CANCELED=2; const val IDLE_REASON_INTERRUPTED=3; const val IDLE_REASON_ERROR=4 } }
