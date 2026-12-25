package org.metadatacenter.terms.domainObjects;

import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.io.Serializable;
import java.util.List;
import org.jspecify.annotations.Nullable;

@JsonPropertyOrder({"description", "numberOfClasses", "categories", "hasOntologyLanguage", "released",
    "creationDate", "homepage", "publication", "documentation", "version", "metricsAvailable", "hasSubmissions"})
@Schema(nullable = true)
public class OntologyDetails implements Serializable {

  @Schema(nullable = true)
  private @Nullable String description;
  private int numberOfClasses;
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private @Nullable List<String> categories;
  @Schema(nullable = true)
  private @Nullable String hasOntologyLanguage;
  @Schema(nullable = true)
  private @Nullable String released;
  @Schema(nullable = true)
  private @Nullable String creationDate;
  @Schema(nullable = true)
  private @Nullable String homepage;
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private @Nullable List<String> publication;
  @Schema(nullable = true)
  private @Nullable String documentation;
  @Schema(nullable = true)
  private @Nullable String version;
  private boolean metricsAvailable;
  private boolean hasSubmissions;

  public OntologyDetails() {
  }

  public OntologyDetails(String description, int numberOfClasses, List<String> categories, String
      hasOntologyLanguage, String released, String creationDate, String homepage, List<String> publication, String
                             documentation, String version, boolean metricsAvailable, boolean hasSubmissions) {
    this.description = description;
    this.numberOfClasses = numberOfClasses;
    this.categories = categories;
    this.hasOntologyLanguage = hasOntologyLanguage;
    this.released = released;
    this.creationDate = creationDate;
    this.homepage = homepage;
    this.publication = publication;
    this.documentation = documentation;
    this.version = version;
    this.metricsAvailable = metricsAvailable;
    this.hasSubmissions = hasSubmissions;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(@Nullable String description) {
    this.description = description;
  }

  public int getNumberOfClasses() {
    return numberOfClasses;
  }

  public void setNumberOfClasses(int numberOfClasses) {
    this.numberOfClasses = numberOfClasses;
  }

  /** Records a known class count. Without one, metricsAvailable stays false and a client shows no number. */
  public void recordClassCount(int classes) {
    this.numberOfClasses = classes;
    this.metricsAvailable = true;
  }

  public @Nullable List<String> getCategories() {
    return categories;
  }

  public void setCategories(List<String> categories) {
    this.categories = categories;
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

  public boolean getMetricsAvailable() { return metricsAvailable; }

  public void setMetricsAvailable(boolean metricsAvailable) { this.metricsAvailable = metricsAvailable; }

  public boolean getHasSubmissions() { return hasSubmissions; }

  public void setHasSubmissions(boolean hasSubmissions) { this.hasSubmissions = hasSubmissions; }

}