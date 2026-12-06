package org.metadatacenter.terms.domainObjects;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
//import com.wordnik.swagger.annotations.ApiModel;

import java.util.List;

//@ApiModel
@JsonPropertyOrder({"description", "numberOfClasses", "categories", "hasOntologyLanguage", "released",
    "creationDate", "homepage", "publication", "documentation", "version"})
@Schema(nullable = true)
public class ValueSetCollectionDetails {

  @Schema(nullable = true)
  private String description;
  private int numberOfClasses;
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private List<String> categories;
  @Schema(nullable = true)
  private String hasOntologyLanguage;
  @Schema(nullable = true)
  private String released;
  @Schema(nullable = true)
  private String creationDate;
  @Schema(nullable = true)
  private String homepage;
  @ArraySchema(arraySchema = @Schema(nullable = true))
  private List<String> publication;
  @Schema(nullable = true)
  private String documentation;
  @Schema(nullable = true)
  private String version;

  public ValueSetCollectionDetails() {
  }

  public ValueSetCollectionDetails(String description, int numberOfClasses, List<String> categories, String
      hasOntologyLanguage, String released, String creationDate, String homepage, List<String> publication, String
                                       documentation, String version) {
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

  public String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public int getNumberOfClasses() {
    return numberOfClasses;
  }

  public void setNumberOfClasses(int numberOfClasses) {
    this.numberOfClasses = numberOfClasses;
  }

  public List<String> getCategories() {
    return categories;
  }

  public void setCategories(List<String> categories) {
    this.categories = categories;
  }

  public String getHasOntologyLanguage() {
    return hasOntologyLanguage;
  }

  public void setHasOntologyLanguage(String hasOntologyLanguage) {
    this.hasOntologyLanguage = hasOntologyLanguage;
  }

  public String getReleased() {
    return released;
  }

  public void setReleased(String released) {
    this.released = released;
  }

  public String getCreationDate() {
    return creationDate;
  }

  public void setCreationDate(String creationDate) {
    this.creationDate = creationDate;
  }

  public String getHomepage() {
    return homepage;
  }

  public void setHomepage(String homepage) {
    this.homepage = homepage;
  }

  public List<String> getPublication() {
    return publication;
  }

  public void setPublication(List<String> publication) {
    this.publication = publication;
  }

  public String getDocumentation() {
    return documentation;
  }

  public void setDocumentation(String documentation) {
    this.documentation = documentation;
  }

  public String getVersion() {
    return version;
  }

  public void setVersion(String version) {
    this.version = version;
  }
}