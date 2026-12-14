package com.dk.demo

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.dk.demo.ui.theme.PylonTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PylonTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .padding(innerPadding)
                            .padding(24.dp)
                    ) {
                        Greeting(
                            name = "Android",
                            modifier = Modifier
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        ArchiveLogsButton()
                        Spacer(modifier = Modifier.height(16.dp))
                        CrashDemoButton()
                        Spacer(modifier = Modifier.height(16.dp))
                        JankDemoButton()
                        Spacer(modifier = Modifier.height(16.dp))
                        MildJankDemoButton()
                        Spacer(modifier = Modifier.height(16.dp))
                        AnrDemoButton()
                        Spacer(modifier = Modifier.height(16.dp))
                        ComponentDemoButtons()
                    }
                }
            }
        }
    }
}

@Composable
fun Greeting(name: String, modifier: Modifier = Modifier) {
    Text(
        text = "Hello $name from Pylon!",
        modifier = modifier
    )
}

@Composable
private fun ArchiveLogsButton() {
    val context = LocalContext.current
    Button(
        onClick = {
            // String-only control channel: the provider merges from the library
            // manifest, so the host never references a Pylon class.
            val authority = "${context.packageName}.pylon.log"
            val result = context.contentResolver.call(
                Uri.parse("content://$authority"),
                "archive",
                "manual",
                null
            )
            val path = result?.getString("path")
            val message = path?.let { "Logs archived to: $it" }
                ?: "No recent logs to archive"
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    ) {
        Text("Archive logs")
    }
}

@Composable
private fun CrashDemoButton() {
    Button(
        onClick = {
            // Throws on a worker thread so the default uncaught exception
            // handler archives the logs. The app process is expected to exit.
            Thread({
                throw IllegalStateException("Pylon demo uncaught exception")
            }, "pylon-demo-crash").start()
        }
    ) {
        Text("Trigger uncaught exception")
    }
}

@Composable
private fun JankDemoButton() {
    Button(
        onClick = {
            // Blocks the main thread long enough for the FrameMetrics monitor
            // to report a UI-thread stall. The UI freezes for half a second on
            // purpose.
            Thread.sleep(500L)
        }
    ) {
        Text("Trigger jank (500ms)")
    }
}

@Composable
private fun MildJankDemoButton() {
    Button(
        onClick = {
            // Above the relative frame-budget jank threshold but below the
            // 200ms main-thread stall threshold: visible in Frame summary only.
            Thread.sleep(80L)
        }
    ) {
        Text("Trigger mild jank (80ms)")
    }
}

@Composable
private fun AnrDemoButton() {
    Button(
        onClick = {
            // Blocks the main thread past the default 3s / 5s thresholds so
            // PylonAnrMonitor writes `long_stall` and then `suspected` to
            // anr.log. Six seconds also exceeds the system input-dispatch
            // budget, so a device with a visible window may raise a real ANR.
            Thread.sleep(6_000L)
        }
    ) {
        Text("Trigger ANR (6s block)")
    }
}

@Composable
private fun ComponentDemoButtons() {
    val context = LocalContext.current
    val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    if (!debuggable) return

    Button(onClick = {
        context.startService(
            Intent().setClassName(context, "com.dk.demo.adapter.DemoService")
        )
    }) {
        Text("Start service")
    }
    Spacer(modifier = Modifier.height(8.dp))
    Button(onClick = {
        context.stopService(
            Intent().setClassName(context, "com.dk.demo.adapter.DemoService")
        )
    }) {
        Text("Stop service")
    }
    Spacer(modifier = Modifier.height(8.dp))
    Button(onClick = {
        context.sendBroadcast(
            Intent()
                .setClassName(context, "com.dk.demo.adapter.DemoReceiver")
                .setAction("com.dk.demo.TRACK_EVENT")
        )
    }) {
        Text("Send broadcast")
    }
}

@Preview(showBackground = true)
@Composable
fun GreetingPreview() {
    PylonTheme {
        Greeting("Android")
    }
}