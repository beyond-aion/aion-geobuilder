package com.aionemu.geobuilder.entries;

import com.aionemu.geobuilder.utils.Matrix4f;
import com.aionemu.geobuilder.utils.Vector3;

import java.util.stream.Stream;

public class EntityEntry {

  public int entityId;
  public String name;
  public Vector3 angle, pos, scale;
  public String mesh;
  public EntryType type = EntryType.NONE;
  public boolean preferBoneMesh;

  public Stream<String> getAllMeshNames() {
    return Stream.ofNullable(mesh);
  }

  public Matrix4f getMatrix() {
    return Matrix4f.createRotationMatrix(angle.x, angle.y, angle.z);
  }
}
