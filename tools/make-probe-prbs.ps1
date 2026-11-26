param(
    [string]$Out = "$PSScriptRoot\probe-prbs.wav",
    [int]$Seconds = 30,
    [int]$SampleRate = 48000,
    [switch]$Push,
    [string]$Serial = ""
)
$ErrorActionPreference = "Stop"
$frames = $Seconds * $SampleRate
$blockFrames = $SampleRate / 100   # 10ms
$blockBytes = $blockFrames * 2
$dataBytes = $frames * 2

$fs = [System.IO.File]::Create($Out)
$bw = [System.IO.BinaryWriter]::new($fs)
try {
    $bw.Write([Text.Encoding]::ASCII.GetBytes("RIFF"))
    $bw.Write([int](36 + $dataBytes))
    $bw.Write([Text.Encoding]::ASCII.GetBytes("WAVEfmt "))
    $bw.Write([int]16)
    $bw.Write([int16]1)
    $bw.Write([int16]1)
    $bw.Write([int]$SampleRate)
    $bw.Write([int]($SampleRate * 2))
    $bw.Write([int16]2)
    $bw.Write([int16]16)
    $bw.Write([Text.Encoding]::ASCII.GetBytes("data"))
    $bw.Write([int]$dataBytes)

    $rng = [uint32]0x12345678
    $seq = 0
    $marker = [int16]27852
    for ($b = 0; $b -lt ($frames / $blockFrames); $b++) {
        for ($m = 0; $m -lt 8; $m++) {
            $mv = if ($m % 2 -eq 0) { $marker } else { -$marker }
            $bw.Write([int16]$mv)
        }
        $bw.Write([int]$seq)
        for ($i = 10; $i -lt $blockFrames; $i++) {
            $rng = $rng -bxor ($rng -shl 13)
            $rng = $rng -bxor ($rng -shr 17)
            $rng = $rng -bxor ($rng -shl 5)
            $v = [int16](($rng -band 0xffff) - 32768)
            $bw.Write($v)
        }
        $seq++
    }
} finally {
    $bw.Dispose()
    $fs.Dispose()
}
Write-Output ("wrote " + $Out + " bytes=" + (Get-Item $Out).Length + " seqBlocks=" + $seq)
if ($Push) {
    $adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
    $args = @()
    if ($Serial) { $args += @("-s", $Serial) }
    & $adb @args push $Out "/storage/emulated/0/Music/probe-prbs.wav"
}
