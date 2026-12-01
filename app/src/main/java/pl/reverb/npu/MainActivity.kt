package pl.reverb.npu

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import pl.reverb.npu.ui.ReverbScreen
import pl.reverb.npu.ui.ReverbViewModel
import pl.reverb.npu.ui.theme.ReverbTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ReverbTheme {
                val vm: ReverbViewModel = viewModel()
                ReverbScreen(viewModel = vm)
            }
        }
    }
}
