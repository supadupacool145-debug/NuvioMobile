package com.nuvio.app.features.player
data class SubtitleTrack(val index:Int,val id:String,val label:String,val language:String?=null,val isSelected:Boolean=false,val isForced:Boolean=false)
data class PlayerPlaybackSnapshot(val isLoading:Boolean=true,val isOpening:Boolean=isLoading,val isPlaying:Boolean=false,val isEnded:Boolean=false,val endedEarly:Boolean=false,val durationMs:Long=0,val positionMs:Long=0,val bufferedPositionMs:Long=0,val playbackSpeed:Float=1f,val videoWidth:Int=0,val videoHeight:Int=0)
