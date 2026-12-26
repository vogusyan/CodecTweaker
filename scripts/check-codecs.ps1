# Run from the repository root after :app:assembleRelease.
$ErrorActionPreference = 'Stop'
$codecClasspath = "app/app/build/intermediates/javac/release/compileReleaseJavaWithJavac/classes;$env:ANDROID_HOME/platforms/android-37.0/android.jar;app/app/libs/*"
& "$env:JAVA_HOME\bin\javac.exe" -encoding UTF-8 -cp $codecClasspath -d .local/tests tests/CodecChecks.java
if ($LASTEXITCODE) { throw 'Test compilation failed' }
& "$env:JAVA_HOME\bin\java.exe" -cp ".local/tests;$codecClasspath" com.lhdcprobe.CodecChecks
if ($LASTEXITCODE) { throw 'Codec checks failed' }
$source = ([xml](Get-Content -Raw -Encoding UTF8 app/app/src/main/res/values/strings.xml)).resources.string.name
$translation = ([xml](Get-Content -Raw -Encoding UTF8 app/app/src/main/res/values-ru/strings.xml)).resources.string.name
if (Compare-Object $source $translation) { throw 'Translation keys differ' }
Write-Output "$($translation.Count) Russian resources verified"
