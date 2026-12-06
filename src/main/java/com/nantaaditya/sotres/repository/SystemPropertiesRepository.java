package com.nantaaditya.sotres.repository;

import com.nantaaditya.sotres.entity.SystemProperties;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.ListCrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface SystemPropertiesRepository extends ListCrudRepository<SystemProperties, Long> {
  List<SystemProperties> findByGroupId(String groupId);
  Optional<SystemProperties> findByGroupIdAndPropertyId(String groupId, String propertyId);

  /** Atomic insert-or-update on the unique (group_id, property_id) index. */
  @Transactional
  @Modifying
  @Query(value = """
      INSERT INTO system_properties (group_id, property_id, property_value)
      VALUES (:groupId, :propertyId, :propertyValue)
      ON CONFLICT (group_id, property_id) DO UPDATE SET property_value = EXCLUDED.property_value
      """, nativeQuery = true)
  void upsert(@Param("groupId") String groupId, @Param("propertyId") String propertyId,
      @Param("propertyValue") String propertyValue);
}
