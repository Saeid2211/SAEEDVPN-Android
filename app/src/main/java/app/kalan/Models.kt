package app.kalan

data class Country(val code: String, val name: String, val flag: String)
val COUNTRIES = listOf(
    Country("US", "آمریکا", "🇺🇸"), Country("DE", "آلمان", "🇩🇪"),
    Country("NL", "هلند", "🇳🇱"), Country("GB", "بریتانیا", "🇬🇧")
)
data class Server(val id: String, val country: String, val name: String, val protocol: String,
                  val raw: String, val host: String, val port: Int)

/** Maximum number of verified, unique candidates exposed by a refresh. */
const val MAX_POOL_SIZE = 30
const val ACTIVE_POOL_SIZE = 10
const val WARM_STANDBY_SIZE = 20

fun serverEndpointKey(s: Server): String =
    "${s.protocol.lowercase()}|${s.host.trim('[', ']').lowercase()}|${s.port}"
