param([string]$NamesCsv = '')
$ErrorActionPreference = 'Continue'
$project = 'D:/ai工作区/音频同步'
$root = "$project/app/build/tmp/kotlin-classes"
$cp = @("$root/debugUnitTest", "$root/debug", 'D:/tools/androidsdk/platforms/android-34/android.jar')
$jars = 'junit-4.13.2.jar','hamcrest-core-1.3.jar','kotlin-stdlib-1.9.24.jar','kotlinx-coroutines-core-jvm-1.8.1.jar','kotlinx-coroutines-test-jvm-1.8.1.jar','kotlinx-coroutines-android-1.8.1.jar','kotlinx-serialization-json-jvm-1.6.3.jar','kotlinx-serialization-core-jvm-1.6.3.jar','annotations-13.0.jar'
foreach ($j in $jars) {
    $f = Get-ChildItem "$env:USERPROFILE\.gradle\caches\modules-2" -Recurse -Filter $j -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($f) { $cp += $f.FullName }
}
if ([string]::IsNullOrWhiteSpace($NamesCsv)) {
    $Names = @('ProtocolTest','DiscoveryTest','ClockSyncTest','PlaybackTimelineTest','JitterBufferTest','PlaybackSchedulerTest','ResamplerTest','AdaptiveDelayControllerTest','ReceiverStatsTest','SourceMonitorMathTest','EncoderPumpTest','PcmCodecTest','MultiReceiverLoopbackTest','ReceiverSessionTest','SourceSessionTest')
} else {
    $Names = $NamesCsv -split ','
}
$classes = $Names | ForEach-Object { $n = $_.Trim(); if ($n -like '*.*') { $n } else { "com.audiostream.minisync.$n" } }
& 'D:/tools/jdk/jdk-17.0.21+9/bin/java.exe' -cp ($cp -join ';') org.junit.runner.JUnitCore @classes 2>&1 | Select-Object -Last 24
