package org.metadatacenter.terms.refresh;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.terms.refresh.RefreshState.Source;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class PublisherMetadataTest {
  private static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
  private final ObjectMapper json = new ObjectMapper();

  @Test void onlyAnExactPublishedAssetWithASha256IsUsable() throws Exception {
    var release = json.createObjectNode();
    var assets = release.putArray("assets");
    var file = assets.addObject().put("name","ncit.owl").put("size",3).put("state","uploaded");
    assertNull(PublisherMetadata.githubDigest(release, "ncit.owl"));
    file.put("digest","sha256:" + HASH);
    assertEquals(HASH, PublisherMetadata.githubDigest(release,"ncit.owl"));
    assertNull(PublisherMetadata.githubDigest(release,"other.owl"));
    assertNull(PublisherMetadata.githubDigest(release.put("draft",true),"ncit.owl"));
    release.put("draft",false);
    assets.add(file.deepCopy());
    assertNull(PublisherMetadata.githubDigest(release,"ncit.owl"));
  }

  @Test void depositRequiresExactNameLengthAndBothDigests(@TempDir Path root) throws Exception {
    var metadata = new PublisherMetadata(root);
    var source = new Source("GAZ","obofoundry","v",HASH,1,"OWL");
    var doc = json.createObjectNode().put("key","gaz.owl").put("size",3).put("status","completed")
        .put("checksum","md5:900150983cd24fb0d6963f7d28e17f72");
    var dir = Files.createDirectories(root.resolve("GAZ/raw"));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc));
    try (var out = new GZIPOutputStream(Files.newOutputStream(dir.resolve(HASH + ".gz")))) {
      out.write(new byte[]{97,98,99});
    }
    assertTrue(metadata.matchesArchive(source,"gaz.owl",doc));
    assertFalse(metadata.matchesArchive(source,"other.owl",doc));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("size",4)));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("checksum","md5:" + "0".repeat(32))));
    Files.writeString(dir.resolve(HASH + ".raw"), "xyz");
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc));
    Files.writeString(dir.resolve("0".repeat(64) + ".raw"), "abc");
    assertFalse(metadata.matchesArchive(new Source("GAZ","obofoundry","v","0".repeat(64),1,"OWL"),"gaz.owl",doc));
  }

  @Test void anAssetThatIsUnfinishedEmptyOrUnhashedIsNotUsable() {
    var release = json.createObjectNode();
    var file = release.putArray("assets").addObject().put("name","go.owl").put("size",3).put("state","uploaded")
        .put("digest","sha256:" + HASH);
    assertEquals(HASH, PublisherMetadata.githubDigest(release,"go.owl"));
    assertNull(PublisherMetadata.githubDigest(release.deepCopy().put("prerelease",true),"go.owl"));
    file.put("state","starter");
    assertNull(PublisherMetadata.githubDigest(release,"go.owl"));
    file.put("state","uploaded").put("size",0);
    assertNull(PublisherMetadata.githubDigest(release,"go.owl"));
    file.put("size",3).put("digest","md5:" + "0".repeat(32));
    assertNull(PublisherMetadata.githubDigest(release,"go.owl"));
  }

  @Test void depositMetadataMustBeCompleteAndTheLocalSourceWellFormed(@TempDir Path root) throws Exception {
    var metadata = new PublisherMetadata(root);
    var source = new Source("GAZ","obofoundry","v",HASH,1,"OWL");
    var doc = json.createObjectNode().put("key","gaz.owl").put("size",3).put("status","completed")
        .put("checksum","md5:900150983cd24fb0d6963f7d28e17f72");
    Files.writeString(Files.createDirectories(root.resolve("GAZ/raw")).resolve(HASH + ".raw"), "abc");
    assertTrue(metadata.matchesArchive(source,"gaz.owl",doc));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("status","pending")));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("size","3")));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("size",0)));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("checksum","sha1:abc")));
    assertFalse(metadata.matchesArchive(new Source("../GAZ","obofoundry","v",HASH,1,"OWL"),"gaz.owl",doc));
    assertFalse(metadata.matchesArchive(new Source("GAZ","obofoundry","v","XYZ",1,"OWL"),"gaz.owl",doc));
    assertFalse(metadata.matchesArchive(source,"gaz.owl",doc.deepCopy().put("size",2)));
  }

  @Test void aPublisherUrlWithNoKnownMetadataServiceHasNoShortcut(@TempDir Path root) throws Exception {
    var metadata = new PublisherMetadata(root);
    var source = new Source("GAZ","obofoundry","v",HASH,1,"OWL");
    assertNull(metadata.digest(source, "https://example.org/gaz.owl"));
    assertNull(metadata.digest(source, "https://github.com/a/b/releases/download/v1/gaz.owl"));
  }
}
