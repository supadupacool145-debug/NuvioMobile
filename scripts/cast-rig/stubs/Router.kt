package androidx.mediarouter.media
import android.content.Context
class MediaRouteSelector { class Builder { fun addControlCategory(s:String)=this; fun build()=MediaRouteSelector() } }
class MediaRouter { class RouteInfo(val id:String){ var isEnabled=true }
 abstract class Callback
 val default=RouteInfo("phone"); val tv=RouteInfo("tv"); var selectedRoute=default; val routes get()=listOf(default,tv); var callbacks=0; var selects=0
 var onSelect:(RouteInfo)->Unit={}
 fun addCallback(s:MediaRouteSelector,c:Callback,f:Int){callbacks++}; fun removeCallback(c:Callback){callbacks--}
 fun selectRoute(r:RouteInfo){ selects++; selectedRoute=r; onSelect(r) }
 companion object { const val CALLBACK_FLAG_REQUEST_DISCOVERY=4; val it=MediaRouter(); fun getInstance(c:Context)=it } }
