package com.aionemu.geobuilder.meshData;

import com.aionemu.geobuilder.utils.Vector3;

import java.util.*;

public class MeshData implements Comparable<MeshData> {

  public List<Vector3> vertices = Collections.emptyList();
  public List<MeshFace> faces = Collections.emptyList();
  private int maxFaceVertexIndex = -1;

  public int materialId = 0;
  public int collisionIntention = CollisionIntention.PHYSICAL.getId();

  public int getMaxFaceVertexIndex() {
    if (maxFaceVertexIndex == -1) {
      for (MeshFace meshFace : faces)
        maxFaceVertexIndex = Math.max(maxFaceVertexIndex, Math.max(meshFace.v0, Math.max(meshFace.v1, meshFace.v2)));
    }
    return maxFaceVertexIndex;
  }

  public int getSize() {
    return vertices.size() * 3 * 4 + faces.size() * 3 * (getMaxFaceVertexIndex() > 0xFF ? 2 : 1) + 4 + 4;
  }

  public void compact() {
    int[] uniqueIndices = new int[vertices.size()];
    Map<Vector3, Integer> unique = new HashMap<>();
    for (int i = 0; i < vertices.size(); i++) {
      int index = i;
      uniqueIndices[i] = unique.computeIfAbsent(vertices.get(i), k -> index);
    }
    Set<MeshFace> newFaces = new LinkedHashSet<>(faces.size()); // ordered set for repeatable file hashes
    for (MeshFace face : faces) {
      face.v0 = uniqueIndices[face.v0];
      face.v1 = uniqueIndices[face.v1];
      face.v2 = uniqueIndices[face.v2];
      if (!face.isDegenerate()) {
        newFaces.add(face);
      }
    }
    Arrays.fill(uniqueIndices, -1);
    List<Vector3> newVertices = new ArrayList<>();
    for (MeshFace face : newFaces) {
      face.v0 = addUniqueVertexAndGetIndex(face.v0, uniqueIndices, newVertices);
      face.v1 = addUniqueVertexAndGetIndex(face.v1, uniqueIndices, newVertices);
      face.v2 = addUniqueVertexAndGetIndex(face.v2, uniqueIndices, newVertices);
    }
    vertices = newVertices;
    faces = new ArrayList<>(newFaces);
    maxFaceVertexIndex = vertices.size() - 1; // all vertices are referenced by faces now
  }

  private int addUniqueVertexAndGetIndex(int oldIndex, int[] newIndices, List<Vector3> newVertices) {
    if (newIndices[oldIndex] == -1) {
      newIndices[oldIndex] = newVertices.size();
      newVertices.add(vertices.get(oldIndex));
    }
    return newIndices[oldIndex];
  }

  public static MeshData merge(MeshData a, MeshData b) {
    MeshData merged = new MeshData();
    merged.materialId = a.materialId;
    merged.collisionIntention = a.collisionIntention;
    merged.vertices = new ArrayList<>(a.vertices.size() + b.vertices.size());
    merged.vertices.addAll(a.vertices);
    merged.vertices.addAll(b.vertices);
    int vertexOffset = a.vertices.size();
    merged.faces = new ArrayList<>(a.faces.size() + b.faces.size());
    for (MeshFace f : a.faces) {
      merged.faces.add(new MeshFace(f.v0, f.v1, f.v2));
    }
    for (MeshFace f : b.faces) {
      merged.faces.add(new MeshFace(f.v0 + vertexOffset, f.v1 + vertexOffset, f.v2 + vertexOffset));
    }
    merged.compact();
    return merged;
  }

  public void sort() {
    sortVertices();
    sortFaces();
  }

  private void sortVertices() {
    Integer[] order = new Integer[vertices.size()];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    Arrays.sort(order, Comparator.comparing(vertices::get));
    List<Vector3> sortedVertices = new ArrayList<>(vertices.size());
    int[] newIndices = new int[vertices.size()];
    for (int i = 0; i < order.length; i++) {
      sortedVertices.add(vertices.get(order[i]));
      newIndices[order[i]] = i;
    }
    vertices = sortedVertices;
    for (MeshFace face : faces) {
      face.v0 = newIndices[face.v0];
      face.v1 = newIndices[face.v1];
      face.v2 = newIndices[face.v2];
    }
  }

  private void sortFaces() {
    faces.forEach(MeshFace::sort);
    faces.sort(null);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    MeshData m = (MeshData) o;
    return materialId == m.materialId && collisionIntention == m.collisionIntention && vertices.equals(m.vertices) && faces.equals(m.faces);
  }

  @Override
  public int hashCode() {
    return Objects.hash(vertices.size(), faces.size(), materialId, collisionIntention);
  }

  @Override
  public int compareTo(MeshData other) {
    int diff = Integer.compare(materialId, other.materialId);
    if (diff != 0)
      return diff;
    diff = Integer.compare(collisionIntention, other.collisionIntention);
    if (diff != 0)
      return diff;
    diff = Integer.compare(vertices.size(), other.vertices.size());
    if (diff != 0)
      return diff;
    diff = Integer.compare(faces.size(), other.faces.size());
    if (diff != 0)
      return diff;
    for (int i = 0; i < vertices.size(); i++) {
      diff = vertices.get(i).compareTo(other.vertices.get(i));
      if (diff != 0)
        return diff;
    }
    for (int i = 0; i < faces.size(); i++) {
      diff = faces.get(i).compareTo(other.faces.get(i));
      if (diff != 0)
        return diff;
    }
    return 0;
  }
}
