package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import java.time.Instant

/** Заглушка: APK собран без Samsung Health Data SDK. Данные идут только из Health Connect. */
@Suppress("UNUSED_PARAMETER")
class SamsungSdkSourceImpl(context: Context) : SamsungSdkSource {
    override val included: Boolean = false

    override suspend fun grantedKinds(): Set<SdkKind> = emptySet()

    override suspend fun read(kind: SdkKind, from: Instant, changesSince: Instant?, out: Collected): SdkRead = SdkRead(0)
}
