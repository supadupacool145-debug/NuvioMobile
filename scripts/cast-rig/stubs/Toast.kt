package android.widget
import android.content.Context
class Toast(val s:String){ fun show(){ shown+=s; println("   TOAST $s") }
 companion object { const val LENGTH_LONG=1; val shown=ArrayList<String>(); fun makeText(c:Context,s:CharSequence,l:Int)=Toast(s.toString()) } }
