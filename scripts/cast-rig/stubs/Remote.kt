@file:Suppress("unused")
package com.google.android.gms.cast.framework.media
import com.google.android.gms.cast.*
class Status(val statusCode:Int){ val isSuccess get()=statusCode==0; val isCanceled get()=statusCode==16 }
class MediaChannelResult(val status:Status)
class PendingResult { private var cb:((MediaChannelResult)->Unit)?=null; private var r:MediaChannelResult?=null
 fun setResultCallback(f:(MediaChannelResult)->Unit){ cb=f; r?.let(f) }
 fun done(code:Int){ if(r!=null) return; r=MediaChannelResult(Status(code)); cb?.invoke(r!!) } }
/** The TV behind this is /tmp/rig/Tv.kt. All on the main thread. */
interface TvApi { fun load(d:MediaLoadRequestData,p:PendingResult); fun play(); fun pause(); fun stop(); fun seek(o:MediaSeekOptions,p:PendingResult); fun tracks(l:LongArray,p:PendingResult); fun status(p:PendingResult); val status:MediaStatus?; val info:MediaInfo?; val position:Long; val duration:Long }
class RemoteMediaClient(val tv:TvApi){ abstract class Callback { open fun onStatusUpdated(){} }
 val callbacks=ArrayList<Callback>(); fun registerCallback(c:Callback){callbacks+=c}; fun unregisterCallback(c:Callback){callbacks-=c}
 val mediaStatus get()=tv.status; val mediaInfo get()=tv.info; val approximateStreamPosition get()=tv.position; val streamDuration get()=tv.duration
 private val s get()=tv.status?.playerState
 val isPlaying get()=s==2; val isPaused get()=s==3; val isBuffering get()=s==4; val isLoadingNextItem get()=false
 fun load(d:MediaLoadRequestData)=PendingResult().also{tv.load(d,it)}; fun play(){tv.play()}; fun pause(){tv.pause()}; fun stop(){tv.stop()}
 fun seek(o:MediaSeekOptions)=PendingResult().also{tv.seek(o,it)}; fun setActiveMediaTracks(l:LongArray)=PendingResult().also{tv.tracks(l,it)}; fun requestStatus()=PendingResult().also{tv.status(it)}; fun setPlaybackRate(d:Double){} }
