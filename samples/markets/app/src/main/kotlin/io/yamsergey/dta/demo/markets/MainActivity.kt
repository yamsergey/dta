package io.yamsergey.dta.demo.markets

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.yamsergey.dta.demo.markets.data.MarketsModel
import io.yamsergey.dta.demo.markets.ui.MarketsRoot
import io.yamsergey.dta.demo.markets.ui.MarketsTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val model = ViewModelProvider(this, object : ViewModelProvider.Factory {
      @Suppress("UNCHECKED_CAST")
      override fun <T : ViewModel> create(modelClass: Class<T>): T = MarketsModel(applicationContext) as T
    })[MarketsModel::class.java]
    model.start()
    setContent { MarketsTheme { MarketsRoot(model) } }
  }
}
