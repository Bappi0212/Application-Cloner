package top.niunaijun.blackbox.utils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BzFileUtilsDeleteTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void deleteDirRemovesBrokenSymlinkAtRoot() throws Exception {
        File target = new File(temporaryFolder.getRoot(), "missing-target");
        File link = new File(temporaryFolder.getRoot(), "broken-link");
        Files.createSymbolicLink(link.toPath(), target.toPath());

        assertFalse(link.exists());
        assertTrue(Files.isSymbolicLink(link.toPath()));
        assertEquals(1, BzFileUtils.deleteDir(link));
        assertFalse(Files.isSymbolicLink(link.toPath()));
    }

    @Test
    public void deleteDirRemovesNestedBrokenSymlink() throws Exception {
        File directory = temporaryFolder.newFolder("directory");
        File target = new File(temporaryFolder.getRoot(), "missing-nested-target");
        File link = new File(directory, "broken-link");
        Files.createSymbolicLink(link.toPath(), target.toPath());

        assertEquals(2, BzFileUtils.deleteDir(directory));
        assertFalse(Files.isSymbolicLink(link.toPath()));
        assertFalse(directory.exists());
    }

    @Test
    public void deleteDirRemovesFoldersAnAppLocked() throws Exception {
        File directory = temporaryFolder.newFolder("locked");
        File readOnly = new File(directory, "files/zoin/abi");
        assertTrue(readOnly.mkdirs());
        assertTrue(new File(readOnly, "lib.so").createNewFile());
        File unlistable = new File(directory, "files/hidden");
        assertTrue(unlistable.mkdirs());
        assertTrue(new File(unlistable, "token").createNewFile());
        assertTrue(readOnly.setWritable(false, false));
        assertTrue(unlistable.setReadable(false, false));
        assertTrue(unlistable.setExecutable(false, false));

        BzFileUtils.deleteDir(directory);

        assertFalse(directory.exists());
    }

    @Test
    public void deleteDirLeavesTheTargetOfADirectorySymlinkAlone() throws Exception {
        File outside = temporaryFolder.newFolder("outside");
        File kept = new File(outside, "kept");
        assertTrue(kept.createNewFile());
        assertTrue(outside.setWritable(false, false));
        File directory = temporaryFolder.newFolder("with-link");
        Files.createSymbolicLink(new File(directory, "link").toPath(), outside.toPath());

        try {
            BzFileUtils.deleteDir(directory);

            assertFalse(directory.exists());
            assertTrue(kept.isFile());
            // The link was removed, not followed: its target keeps the permissions it had.
            assertFalse(outside.canWrite());
        } finally {
            outside.setWritable(true, true);
        }
    }

    @Test
    public void existsOrIsSymlinkDetectsDanglingLinksThatFileExistsMisses() throws Exception {
        File target = new File(temporaryFolder.getRoot(), "missing-target-for-presence-check");
        File link = new File(temporaryFolder.getRoot(), "broken-link-for-presence-check");
        Files.createSymbolicLink(link.toPath(), target.toPath());

        assertFalse(link.exists());
        assertTrue(BzFileUtils.existsOrIsSymlink(link));

        assertEquals(1, BzFileUtils.deleteDir(link));
        assertFalse(BzFileUtils.existsOrIsSymlink(link));
    }

    @Test
    public void containedPathCheckRejectsSymlinkedAncestorsAndEscapes() throws Exception {
        File root = temporaryFolder.newFolder("trusted-root");
        File outside = temporaryFolder.newFolder("outside-root");
        File normalTarget = new File(root, "data/user/12/com.example.app");
        assertTrue(BzFileUtils.isContainedWithoutSymlinks(root, normalTarget));

        File userParent = new File(root, "data/user");
        assertTrue(userParent.mkdirs());
        File userLink = new File(userParent, "12");
        Files.createSymbolicLink(userLink.toPath(), outside.toPath());
        File escapedTarget = new File(userLink, "com.example.app");

        assertFalse(BzFileUtils.isContainedWithoutSymlinks(root, escapedTarget));
        assertFalse(BzFileUtils.isContainedWithoutSymlinks(root,
                new File(temporaryFolder.getRoot(), "outside-root/other")));
    }
}
