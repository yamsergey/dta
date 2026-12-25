package io.yamsergey.dta.demo.markets

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.yamsergey.dta.demo.markets.ui.MarketsRoot
import io.yamsergey.dta.demo.markets.ui.MarketsTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val model = (application as MarketsApp).model
    model.start()
    setContent { MarketsTheme { MarketsRoot(model) } }
  }
}
