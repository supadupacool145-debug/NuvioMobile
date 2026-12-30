package android.net
import java.net.InetAddress
class Network; class LinkAddress(val address: InetAddress); class LinkProperties(val linkAddresses: List<LinkAddress>)
class NetworkCapabilities { fun hasTransport(t:Int)= t==TRANSPORT_WIFI; companion object { const val TRANSPORT_WIFI=1; const val TRANSPORT_ETHERNET=3; const val TRANSPORT_VPN=4 } }
class ConnectivityManager(var address: InetAddress?) { val allNetworks get()= arrayOf(Network()); fun getNetworkCapabilities(n:Network):NetworkCapabilities?=NetworkCapabilities(); fun getLinkProperties(n:Network):LinkProperties?=LinkProperties(listOfNotNull(address).map(::LinkAddress)) }
class Uri(val s:String){ companion object { fun parse(s:String)=Uri(s) } }
