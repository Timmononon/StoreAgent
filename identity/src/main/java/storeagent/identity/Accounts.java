package storeagent.identity;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

interface Accounts extends JpaRepository<Account, Integer> {
  Optional<Account> findByUsername(String username);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select a from Account a where a.id=:id")
  Optional<Account> lockId(@Param("id") int id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select a from Account a where a.username=:name")
  Optional<Account> lockName(@Param("name") String name);

  Page<Account> findByUsernameContainingOrderByIdAsc(String query, Pageable page);

  long countByEnabledTrueAndRole(String role);
}
