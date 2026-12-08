package us.bringardner.parley.files.test;

import java.io.IOException;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/** A memory file system that starts in /home/me, as a server that puts a user in a home folder does. */
public class StartFolderFactory extends MemoryFileSourceFactory {
	private static final long serialVersionUID = 1L;
	public static final String ID = "startfolder-test";

	@Override
	public String getTypeId() {
		return ID;
	}

	@Override
	public synchronized FileSource getCurrentDirectory() throws IOException {
		FileSource home = createFileSource("/home/me");
		if( !home.exists() ) {
			home.mkdirs();
		}
		return home;
	}
}
