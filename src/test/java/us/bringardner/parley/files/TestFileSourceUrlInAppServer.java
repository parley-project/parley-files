package us.bringardner.parley.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A web application's classes are in its own class loader and the server has already installed its own URL handler
 * factory: the JVM can't find the {@code filesource:} handler ("unknown protocol: filesource"). A child JVM is
 * set up that way: the library is loaded by a class loader the system class loader doesn't know, after a factory
 * that knows no protocol was installed.
 */
public class TestFileSourceUrlInAppServer {

	private static final String LAUNCHER = String.join("\n",
			"import java.io.File;",
			"import java.net.*;",
			"import java.util.*;",
			"public class Launcher {",
			"  public static void main(String[] args) throws Exception {",
			"    URL.setURLStreamHandlerFactory(protocol -> null);",
			"    List<URL> urls = new ArrayList<>();",
			"    for (String p : args[0].split(File.pathSeparator)) { urls.add(new File(p).toURI().toURL()); }",
			"    try (URLClassLoader cl = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {",
			"      Thread.currentThread().setContextClassLoader(cl);",
			"      Class<?> c = Class.forName(\"us.bringardner.parley.files.FileSourceFactory\", true, cl);",
			"      Object fs = c.getMethod(\"getFileSource\", String.class).invoke(null, args[1]);",
			"      System.out.println(\"OK \" + fs.getClass().getMethod(\"getAbsolutePath\").invoke(fs));",
			"    }",
			"  }",
			"}");

	@Test
	public void aFileSourceUrlWorksWhereTheJvmCanNotFindItsHandler(@TempDir Path dir) throws Exception {
		Path src = dir.resolve("Launcher.java");
		Files.write(src, LAUNCHER.getBytes(StandardCharsets.UTF_8));
		File folder = dir.resolve("data").toFile();
		assertTrue(folder.mkdirs());
		String url = "filesource:" + folder.getAbsolutePath().replace(File.separatorChar, '/') + "?sourcetype=fileproxy";
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		ProcessBuilder pb = new ProcessBuilder(java, src.toString(), System.getProperty("java.class.path"), url);
		pb.environment().remove("JAVA_TOOL_OPTIONS");
		pb.redirectErrorStream(true);
		pb.redirectOutput(dir.resolve("out.txt").toFile());
		Process p = pb.start();
		try {
			assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the child JVM did not finish");
		} finally {
			p.destroyForcibly();
		}
		String out = new String(Files.readAllBytes(dir.resolve("out.txt")), StandardCharsets.UTF_8);
		assertTrue(out.contains("OK "), out);
		assertEquals(0, p.exitValue(), out);
	}
}
