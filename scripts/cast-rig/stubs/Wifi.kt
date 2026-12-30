package android.net.wifi
class WifiManager { var lock:WifiLock?=null; fun createWifiLock(m:Int,t:String)=WifiLock().also{lock=it}
 class WifiLock { var isHeld=false; fun setReferenceCounted(b:Boolean){}; fun acquire(){isHeld=true}; fun release(){isHeld=false} }
 companion object { const val WIFI_MODE_FULL_HIGH_PERF=3 } }
