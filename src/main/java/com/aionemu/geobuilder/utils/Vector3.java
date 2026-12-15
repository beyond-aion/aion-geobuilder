package com.aionemu.geobuilder.utils;

import java.util.Objects;

public class Vector3 implements Comparable<Vector3> {

  public float x, y, z;

  public Vector3(float x, float y, float z) {
    this.x = x == 0f ? 0f : x;
    this.y = y == 0f ? 0f : y;
    this.z = z == 0f ? 0f : z;
  }

  public Vector3() {}

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    Vector3 vector3 = (Vector3) o;
    return Float.compare(vector3.x, x) == 0 && Float.compare(vector3.y, y) == 0 && Float.compare(vector3.z, z) == 0;
  }

  @Override
  public int hashCode() {
    return Objects.hash(x, y, z);
  }

  @Override
  public String toString() {
    return "{X:" + x + ", Y:" + y + ", Z:" + z + "}";
  }

  public static Vector3 transform(Vector3 position, Matrix4f matrix) {
    float num = (((position.x * matrix.m11) + (position.y * matrix.m21)) + (position.z * matrix.m31)) + matrix.m41;
    float num2 = (((position.x * matrix.m12) + (position.y * matrix.m22)) + (position.z * matrix.m32)) + matrix.m42;
    float num3 = (((position.x * matrix.m13) + (position.y * matrix.m23)) + (position.z * matrix.m33)) + matrix.m43;
    return new Vector3(num, num2, num3);
  }

  @Override
  public int compareTo(Vector3 vector3) {
    int diff = Float.compare(x, vector3.x);
    if (diff != 0)
      return diff;
    diff = Float.compare(y, vector3.y);
    if (diff != 0)
      return diff;
    return Float.compare(z, vector3.z);
  }
}
