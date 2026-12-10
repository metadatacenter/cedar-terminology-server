package org.metadatacenter.terms.bioportal.domainObjects;

import org.jspecify.annotations.Nullable;


public class BpOntologyMetrics {

  private @Nullable String id;
  private @Nullable String created;
  private @Nullable String classes;
  private @Nullable String individuals;
  private @Nullable String properties;
  private @Nullable String maxDepth;
  private @Nullable String maxChildCount;
  private @Nullable String averageChildCount;
  private @Nullable String classesWithOneChild;
  private @Nullable String classesWithMoreThan25Children;
  private @Nullable String classesWithNoDefinition;

  public BpOntologyMetrics() {
  }

  public BpOntologyMetrics(String id, String created, String classes, String individuals, String properties, String
      maxDepth, String maxChildCount, String averageChildCount, String classesWithOneChild, String
      classesWithMoreThan25Children, String classesWithNoDefinition) {
    this.id = id;
    this.created = created;
    this.classes = classes;
    this.individuals = individuals;
    this.properties = properties;
    this.maxDepth = maxDepth;
    this.maxChildCount = maxChildCount;
    this.averageChildCount = averageChildCount;
    this.classesWithOneChild = classesWithOneChild;
    this.classesWithMoreThan25Children = classesWithMoreThan25Children;
    this.classesWithNoDefinition = classesWithNoDefinition;
  }

  public @Nullable String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getCreated() {
    return created;
  }

  public void setCreated(String created) {
    this.created = created;
  }

  public @Nullable String getClasses() {
    return classes;
  }

  public void setClasses(String classes) {
    this.classes = classes;
  }

  public @Nullable String getIndividuals() {
    return individuals;
  }

  public void setIndividuals(String individuals) {
    this.individuals = individuals;
  }

  public @Nullable String getProperties() {
    return properties;
  }

  public void setProperties(String properties) {
    this.properties = properties;
  }

  public @Nullable String getMaxDepth() {
    return maxDepth;
  }

  public void setMaxDepth(String maxDepth) {
    this.maxDepth = maxDepth;
  }

  public @Nullable String getMaxChildCount() {
    return maxChildCount;
  }

  public void setMaxChildCount(String maxChildCount) {
    this.maxChildCount = maxChildCount;
  }

  public @Nullable String getAverageChildCount() {
    return averageChildCount;
  }

  public void setAverageChildCount(String averageChildCount) {
    this.averageChildCount = averageChildCount;
  }

  public @Nullable String getClassesWithOneChild() {
    return classesWithOneChild;
  }

  public void setClassesWithOneChild(String classesWithOneChild) {
    this.classesWithOneChild = classesWithOneChild;
  }

  public @Nullable String getClassesWithMoreThan25Children() {
    return classesWithMoreThan25Children;
  }

  public void setClassesWithMoreThan25Children(String classesWithMoreThan25Children) {
    this.classesWithMoreThan25Children = classesWithMoreThan25Children;
  }

  public @Nullable String getClassesWithNoDefinition() {
    return classesWithNoDefinition;
  }

  public void setClassesWithNoDefinition(String classesWithNoDefinition) {
    this.classesWithNoDefinition = classesWithNoDefinition;
  }

  @Override
  public String toString() {
    return "BpOntologyMetrics{" +
        "id='" + id + '\'' +
        ", created='" + created + '\'' +
        ", classes='" + classes + '\'' +
        ", individuals='" + individuals + '\'' +
        ", properties='" + properties + '\'' +
        ", maxDepth='" + maxDepth + '\'' +
        ", maxChildCount='" + maxChildCount + '\'' +
        ", averageChildCount='" + averageChildCount + '\'' +
        ", classesWithOneChild='" + classesWithOneChild + '\'' +
        ", classesWithMoreThan25Children='" + classesWithMoreThan25Children + '\'' +
        ", classesWithNoDefinition='" + classesWithNoDefinition + '\'' +
        '}';
  }
}
