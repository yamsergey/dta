package io.yamsergey.dta.demo.markets

import android.app.Application
import io.yamsergey.dta.demo.markets.data.MarketsModel

class MarketsApp : Application() {
  lateinit var model: MarketsModel
    private set

  override fun onCreate() {
    super.onCreate()
    model = MarketsModel(this)
  }
}
