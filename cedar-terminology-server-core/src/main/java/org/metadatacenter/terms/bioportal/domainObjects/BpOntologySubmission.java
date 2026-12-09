package org.metadatacenter.terms.bioportal.domainObjects;


import java.util.List;
import org.jspecify.annotations.Nullable;

public class BpOntologySubmission {

  private @Nullable String hasOntologyLanguage;
  private @Nullable String released;
  private @Nullable String creationDate;
  private @Nullable String homepage;
  private @Nullable List<String> publication;
  private @Nullable String documentation;
  private @Nullable String version;
  private @Nullable String description;

  public BpOntologySubmission() {
  }

  public BpOntologySubmission(String hasOntologyLanguage, String released, String creationDate, String homepage,
                              List<String> publication, String documentation, String version, String description) {
    this.hasOntologyLanguage = hasOntologyLanguage;
    this.released = released;
    this.creationDate = creationDate;
    this.homepage = homepage;
    this.publication = publication;
    this.documentation = documentation;
    this.version = version;
    this.description = description;
  }

  public @Nullable String getHasOntologyLanguage() {
    return hasOntologyLanguage;
  }

  public void setHasOntologyLanguage(@Nullable String hasOntologyLanguage) {
    this.hasOntologyLanguage = hasOntologyLanguage;
  }

  public @Nullable String getReleased() {
    return released;
  }

  public void setReleased(@Nullable String released) {
    this.released = released;
  }

  public @Nullable String getCreationDate() {
    return creationDate;
  }

  public void setCreationDate(@Nullable String creationDate) {
    this.creationDate = creationDate;
  }

  public @Nullable String getHomepage() {
    return homepage;
  }

  public void setHomepage(@Nullable String homepage) {
    this.homepage = homepage;
  }

  public @Nullable List<String> getPublication() {
    return publication;
  }

  public void setPublication(@Nullable List<String> publication) {
    this.publication = publication;
  }

  public @Nullable String getDocumentation() {
    return documentation;
  }

  public void setDocumentation(@Nullable String documentation) {
    this.documentation = documentation;
  }

  public @Nullable String getVersion() {
    return version;
  }

  public void setVersion(@Nullable String version) {
    this.version = version;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(@Nullable String description) {
    this.description = description;
  }
}
