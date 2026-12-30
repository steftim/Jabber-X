package org.thunderdog.challegram.push

import android.content.Context
import tgx.bridge.DeviceTokenRetriever
import tgx.bridge.TokenRetrieverListener

/**
 * Push-сервісу немає: сповіщення надходять через власне постійне з'єднання з XMPP-сервером.
 */
class NoDeviceTokenRetriever : DeviceTokenRetriever("none") {
  override fun isAvailable(context: Context): Boolean = false

  override fun performInitialization(context: Context): Boolean = false

  override fun fetchDeviceToken(context: Context, listener: TokenRetrieverListener) =
    listener.onTokenRetrievalError("PUSH_NOT_USED", null)
}
