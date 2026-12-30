package io.github.seud0nym.moneyredux.server.standalone;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Whether a folder is on a network drive or is synced by a cloud service, as far as that can be
 * told: by what the system says of it, by the names those services give their folders, and by the
 * files some keep there. It only ever warns, so a name that merely looks like one does no harm.
 */
public final class PlaceRisks {

  /** File stores on another machine, by {@link java.nio.file.FileStore#type}. */
  private static final Set<String> NETWORK_TYPES =
      Set.of(
          "nfs",
          "nfs4",
          "cifs",
          "smb2",
          "smb3",
          "smbfs",
          "afpfs",
          "webdav",
          "9p",
          "afs",
          "ceph",
          "glusterfs",
          "ncpfs",
          "lustre",
          "davfs",
          "fuse.sshfs",
          "fuse.davfs2",
          "fuse.glusterfs",
          "fuse.rclone");

  /** The names of synced folders, with what some services add, such as {@code OneDrive - Work}. */
  private static final Pattern SYNCED_NAME =
      Pattern.compile(
          "(onedrive|dropbox|google ?drive|nextcloud|owncloud|box sync|pcloud ?drive|megasync"
              + "|proton ?drive|syncthing|resilio sync|tresorit|icloud ?drive|cloudstorage)"
              + "([ ._(-].*)?"
              // Google Drive's own drive on Windows, a Box folder, iCloud Drive on macOS.
              + "|my drive|box|mobile documents",
          Pattern.CASE_INSENSITIVE);

  /** What Dropbox, Syncthing, Resilio Sync, Google Drive and Nextcloud keep in a synced folder. */
  private static final List<String> SYNC_FILES =
      List.of(
          ".dropbox",
          ".dropbox.cache",
          ".stfolder",
          ".sync",
          ".tmp.drivedownload",
          ".nextcloudsync.log");

  private static final List<String> ONEDRIVE_VARIABLES =
      List.of("OneDrive", "OneDriveConsumer", "OneDriveCommercial");

  private PlaceRisks() {}

  /**
   * @param folder an existing folder
   * @return null if nothing tells of a risk; a network drive comes before a sync
   */
  public static PlaceRisk of(Path folder) {
    boolean windows =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    return of(
        folder,
        System.getenv(),
        windows ? WindowsPlaces::isRemote : PlaceRisks::isNetworkStore,
        windows ? WindowsPlaces::isSyncRoot : _ -> false);
  }

  /** As above, with what the system says. */
  static PlaceRisk of(
      Path folder, Map<String, String> env, Predicate<Path> isRemote, Predicate<Path> isSynced) {
    List<Path> paths = new ArrayList<>(List.of(folder.toAbsolutePath()));
    try {
      // Through links, and on Windows from a drive letter to the share it stands for.
      Path real = folder.toRealPath();
      if (!real.equals(paths.getFirst())) {
        paths.add(real);
      }
    } catch (IOException | RuntimeException e) {
      // The path as given then.
    }
    if (paths.stream().anyMatch(p -> isShare(p) || isRemote.test(p))) {
      return PlaceRisk.NETWORK;
    }
    boolean synced =
        paths.stream().anyMatch(p -> isNamedSynced(p) || isInOneDrive(p, env) || isSynced.test(p));
    return synced ? PlaceRisk.SYNCED : null;
  }

  /** A path such as {@code \\server\share}. */
  private static boolean isShare(Path path) {
    return path.getRoot() != null && path.getRoot().toString().startsWith("\\\\");
  }

  private static boolean isNamedSynced(Path path) {
    for (Path at = path; at != null; at = at.getParent()) {
      if (at.getFileName() != null && SYNCED_NAME.matcher(at.getFileName().toString()).matches()) {
        return true;
      }
      for (String file : SYNC_FILES) {
        if (Files.exists(at.resolve(file))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isInOneDrive(Path path, Map<String, String> env) {
    for (String variable : ONEDRIVE_VARIABLES) {
      String at = env.get(variable);
      try {
        if (at != null && !at.isBlank() && path.startsWith(Path.of(at))) {
          return true;
        }
      } catch (InvalidPathException e) {
        // Not a folder.
      }
    }
    return false;
  }

  private static boolean isNetworkStore(Path path) {
    try {
      return NETWORK_TYPES.contains(Files.getFileStore(path).type().toLowerCase(Locale.ROOT));
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }
}
