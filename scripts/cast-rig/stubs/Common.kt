package com.nuvio.app.features.player.cast
data class CastConnection(val connected:Boolean=false,val deviceName:String?=null)
data class CastRequest(val sourceUrl:String,val headers:Map<String,String>,val streamType:String?,val filename:String?,val title:String,val subtitle:String?,val artworkUrl:String?,val startPositionMs:Long,val audioLanguages:List<String> = emptyList())
