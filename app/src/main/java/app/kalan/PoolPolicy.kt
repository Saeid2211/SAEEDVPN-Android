package app.kalan

/** Single source of truth for the signed pool layout. */
object PoolPolicy {
    const val VISIBLE = 10
    const val WARM_STANDBY = 20
    const val PUBLISHED = VISIBLE + WARM_STANDBY
}
