"""Build a self-contained Java 11 jar with pinned, verified dependencies."""
import hashlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
from urllib.request import urlopen
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parent
CACHE = ROOT / ".deps"
MAVEN = "https://repo.maven.apache.org/maven2/"
ARTIFACTS = {
    "postgresql.jar": (MAVEN + "org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar",
                       "9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881"),
    "gson.jar": (MAVEN + "com/google/code/gson/gson/2.13.2/gson-2.13.2.jar",
                 "dd0ce1b55a3ed2080cb70f9c655850cda86c206862310009dcb5e5c95265a5e0"),
    "h2.jar": (MAVEN + "com/h2database/h2/2.3.232/h2-2.3.232.jar",
               "8dae62d22db8982c3dcb3826edb9c727c5d302063a67eef7d63d82de401f07d3"),
    "echarts.min.js": ("https://registry.npmjs.org/echarts/-/echarts-5.6.0.tgz",
                       "bf4a223524e40b77c304bec67e1222cf551f14880cf42c69dc046558e11c07b1"),
}


def dependencies():
    CACHE.mkdir(exist_ok=True)
    for name, (url, digest) in ARTIFACTS.items():
        target = CACHE / name
        if target.exists():
            data = target.read_bytes()
        else:
            with urlopen(url, timeout=60) as response:
                data = response.read()
            if name == "echarts.min.js":
                with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
                    data = archive.extractfile("package/dist/echarts.min.js").read()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError("SHA-256 mismatch for " + name)
        if not target.exists():
            target.write_bytes(data)


def compile_sources(sources, classes, classpath):
    subprocess.run(["javac", "--release", "11", "-encoding", "UTF-8", "-d", classes,
                    "-cp", classpath, *sorted(sources)], check=True)


def assemble(classes, output):
    with ZipFile(output, "w") as jar:
        def put(path, content):
            if path in jar.NameToInfo:
                raise ValueError("Duplicate jar entry: " + path)
            jar.writestr(ZipInfo(path), content, compress_type=ZIP_DEFLATED)

        put("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\r\nMain-Class: io.github.keksen64.pg9010.Main\r\n\r\n")
        for name in ("LICENSE", "NOTICE"):
            put("META-INF/" + name, Path(name).read_bytes())
        for path in sorted(Path("licenses").iterdir()):
            put("META-INF/" + path.as_posix(), path.read_bytes())
        drivers = []
        for name in ARTIFACTS:
            if not name.endswith(".jar"):
                continue
            with ZipFile(CACHE / name) as dep:
                for path in dep.namelist():
                    if path.endswith("/") or path.startswith("META-INF/versions/") or path == "META-INF/MANIFEST.MF":
                        continue
                    if path == "META-INF/LICENSE":
                        put("META-INF/licenses/" + name + "/LICENSE", dep.read(path))
                    elif path == "META-INF/services/java.sql.Driver":
                        drivers.append(dep.read(path).strip())
                    else:
                        put(path, dep.read(path))
        put("META-INF/services/java.sql.Driver", b"\n".join(drivers) + b"\n")
        for path in sorted(classes.rglob("*.class")):
            put(path.relative_to(classes).as_posix(), path.read_bytes())
        for name in ("index.html", "app.js", "i18n.js", "styles.css"):
            put("web/" + name, (Path("resources/web") / name).read_bytes())
        put("web/vendor/echarts.min.js", (CACHE / "echarts.min.js").read_bytes())


def main():
    os.chdir(ROOT)
    dependencies()
    output = Path("pg-9010.jar")
    with tempfile.TemporaryDirectory(dir=ROOT) as directory:
        temp = Path(directory)
        libs = os.pathsep.join(str(CACHE / name) for name in ARTIFACTS if name.endswith(".jar"))
        compile_sources(Path("src/main/java").rglob("*.java"), temp / "classes", libs)
        candidate = temp / output
        assemble(temp / "classes", candidate)
        if "--test" in sys.argv:
            compile_sources(Path("tests").glob("*.java"), temp / "tests", candidate)
            subprocess.run(["java", "-Xmx512m", "-cp", os.pathsep.join([str(temp / "tests"), str(candidate)]),
                            "io.github.keksen64.pg9010.AnalyticsTest", temp / "history"], check=True)
        candidate.replace(output)
    print(hashlib.sha256(output.read_bytes()).hexdigest(), output)


if __name__ == "__main__":
    main()
