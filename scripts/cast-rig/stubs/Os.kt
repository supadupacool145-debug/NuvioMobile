package android.os
class PowerManager { var lock:WakeLock?=null; fun newWakeLock(m:Int,t:String)=WakeLock().also{lock=it}
 class WakeLock { var isHeld=false; fun setReferenceCounted(b:Boolean){}; fun acquire(t:Long){isHeld=true}; fun release(){isHeld=false} }
 companion object { const val PARTIAL_WAKE_LOCK=1 } }
object SystemClock { fun elapsedRealtime()=System.nanoTime()/1_000_000 }
