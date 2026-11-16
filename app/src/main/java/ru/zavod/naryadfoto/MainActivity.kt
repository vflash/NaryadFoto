package ru.zavod.naryadfoto

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.remember
import ru.zavod.naryadfoto.ui.AppNav
import ru.zavod.naryadfoto.ui.NaryadFotoTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            NaryadFotoTheme {
                val graph = remember { AppGraph(this) }
                AppNav(graph)
            }
        }
    }
}
