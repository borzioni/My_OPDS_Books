param(
    [Parameter(Mandatory=$true)][string]$Sdk,
    [Parameter(Mandatory=$true)][string]$Jdk,
    [string]$SigningDirectory
)
$ErrorActionPreference='Stop'
$root=$PSScriptRoot
if (!$SigningDirectory) { $SigningDirectory=Join-Path $root '../.opds-signing' }
$appConfig=Get-Content -LiteralPath (Join-Path $root 'app/build.gradle') -Raw
$id=[regex]::Match($appConfig,"(?m)^\s*applicationId\s+'([^']+)'\s*$")
$code=[regex]::Match($appConfig,'(?m)^\s*versionCode\s+(\d+)\s*$')
$name=[regex]::Match($appConfig,"(?m)^\s*versionName\s+'([0-9.]+)'\s*$")
if (!$id.Success -or !$code.Success -or !$name.Success) { throw 'Android application ID or version missing from app/build.gradle' }
$applicationId=$id.Groups[1].Value
$versionCode=$code.Groups[1].Value
$versionName=$name.Groups[1].Value
$platform=Join-Path $Sdk 'platforms/android-36/android.jar'
$buildTools=Join-Path $Sdk 'build-tools/36.0.0'
if (!(Test-Path $buildTools)) { $buildTools=Join-Path $Sdk 'build-tools/android-16' }
$out=Join-Path $root 'build'
$classes=Join-Path $out 'classes'
$dex=Join-Path $out 'r8-dex'
New-Item -ItemType Directory -Force $out,$classes,$dex | Out-Null
function Run($program,[string[]]$arguments) {
    & $program @arguments
    if ($LASTEXITCODE -ne 0) { throw "$program exited with $LASTEXITCODE" }
}
$manifest=Join-Path $root 'app/src/main/AndroidManifest.xml'
$java=Join-Path $Jdk 'bin/java.exe'
$javac=Join-Path $Jdk 'bin/javac.exe'
$aapt = Join-Path $buildTools 'aapt2.exe'
$compiled = Join-Path $out 'compiled-res.zip'
$generated = Join-Path $out 'generated'
$package = Join-Path $out 'resources.apk'
$dependencies=@(& python (Join-Path $root 'fetch-build-dependencies.py') (Join-Path $out 'dependencies'))
if ($LASTEXITCODE -ne 0) { throw 'Could not prepare verified Android dependencies.' }
$classpath=(@($platform)+$dependencies) -join [IO.Path]::PathSeparator
Run $aapt @('compile','--dir',(Join-Path $root 'app/src/main/res'),'-o',$compiled)
$resourceRules=Join-Path $out 'aapt-keep.pro'
Run $aapt @('link','-I',$platform,'--manifest',$manifest,'--rename-manifest-package',$applicationId,'--min-sdk-version','29','--target-sdk-version','36','--version-code',$versionCode,'--version-name',$versionName,'--java',$generated,'--proguard',$resourceRules,'-o',$package,$compiled)
$sources=@(Get-ChildItem (Join-Path $root 'app/src/main/java') -Recurse -Filter '*.java' | ForEach-Object FullName)
$sources += @(Get-ChildItem $generated -Recurse -Filter 'R.java' | ForEach-Object FullName)
Run $javac (@('-encoding','UTF-8','--release','11','-classpath',$classpath,'-d',$classes)+$sources)
$program=@(Get-ChildItem $classes -Recurse -Filter '*.class' | ForEach-Object FullName)
$rules=@('--pg-conf',$resourceRules)
foreach ($jar in $dependencies) {
    $consumerRules=[IO.Path]::ChangeExtension($jar,'.pro')
    if (Test-Path -LiteralPath $consumerRules) { $rules+=@('--pg-conf',$consumerRules) }
}
$mapping=Join-Path $out "My_OPDS_Books_${versionName}-${versionCode}-mapping.txt"
Run $java (@('-cp',(Join-Path $buildTools 'lib/d8.jar'),'com.android.tools.r8.R8','--release','--lib',$platform,'--min-api','29','--output',$dex,'--pg-map-output',$mapping)+$rules+$program+$dependencies)
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$archive=[IO.Compression.ZipFile]::Open($package,[IO.Compression.ZipArchiveMode]::Update)
try { [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,(Join-Path $dex 'classes.dex'),'classes.dex') | Out-Null }
finally { $archive.Dispose() }
$aligned=Join-Path $out 'aligned.apk'
Run (Join-Path $buildTools 'zipalign.exe') @('-f','4',$package,$aligned)
$key=Join-Path $SigningDirectory 'opds-world.p12'
$passwordFile=Join-Path $SigningDirectory 'opds-world.dpapi'
if (!(Test-Path -LiteralPath $key -PathType Leaf) -or !(Test-Path -LiteralPath $passwordFile -PathType Leaf)) {
    throw 'OPDS signing key or Windows-protected password file is missing.'
}
$apk=Join-Path $out "My_OPDS_Books_${versionName}-${versionCode}.apk"
$signer=Join-Path $buildTools 'lib/apksigner.jar'
$password=ConvertTo-SecureString ((Get-Content -LiteralPath $passwordFile -Raw).Trim())
$ptr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($password)
try {
    $env:OPDS_APKSIGNER_PASSWORD=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)
    Run $java @('-jar',$signer,'sign','--ks',$key,'--ks-pass','env:OPDS_APKSIGNER_PASSWORD',
        '--v1-signing-enabled','true','--out',$apk,$aligned)
} finally {
    Remove-Item Env:OPDS_APKSIGNER_PASSWORD -ErrorAction SilentlyContinue
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
    $password.Dispose()
}
Run $java @('-jar',$signer,'verify','--verbose',$apk)
Run (Join-Path $buildTools 'aapt2.exe') @('dump','badging',$apk)
Run python @((Join-Path $root 'publish-github-release.py'),"${versionName}-${versionCode}")


