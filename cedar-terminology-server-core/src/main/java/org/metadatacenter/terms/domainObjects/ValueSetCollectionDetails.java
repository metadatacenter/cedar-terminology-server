package org.metadatacenter.terms.domainObjects;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
//import com.wordnik.swagger.annotations.ApiModel;

import java.util.List;
import org.jspecify.annotations.Nullable;

//@ApiModel
@JsonPropertyOrder({"description", "numberOfClasses", "categories", "hasOntologyLanguage", "released",
    "creationDate", "homepage", "publication", "documentation", "version"})
@Schema(nullable = true)
public class ValueSetCollectionDetails {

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

  public ValueSetCollectionDetails() {
  }

  public ValueSetCollectionDetails(@Nullable String description, int numberOfClasses, @Nullable List<String> categories, @Nullable String
      hasOntologyLanguage, @Nullable String released, @Nullable String creationDate, @Nullable String homepage, @Nullable List<String> publication, @Nullable String
                                       documentation, @Nullable String version) {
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
}