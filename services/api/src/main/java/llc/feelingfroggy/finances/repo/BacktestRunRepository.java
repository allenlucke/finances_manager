package llc.feelingfroggy.finances.repo;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.BacktestRun;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BacktestRunRepository extends JpaRepository<BacktestRun, Long> {

    @Query("select r from BacktestRun r join fetch r.security where r.userId = :userId "
        + "order by r.createdAt desc")
    List<BacktestRun> findRecentForUser(@Param("userId") Long userId, Pageable page);

    @Query("select r from BacktestRun r join fetch r.security where r.id = :id and r.userId = :userId")
    Optional<BacktestRun> findForUser(@Param("id") Long id, @Param("userId") Long userId);

    @Query("select r from BacktestRun r join fetch r.security s where r.userId = :userId and r.id in :ids "
        + "order by s.symbol")
    List<BacktestRun> findAllForUser(@Param("userId") Long userId, @Param("ids") Collection<Long> ids);

    /**
     * Every run that asked the same thing of a different symbol: the same rule, settings, bars,
     * dates and costs. That is what one study is, so nothing else has to record it.
     */
    @Query("select r from BacktestRun r join fetch r.security where r.userId = :userId "
        + "and r.provider = :#{#like.provider} and r.kind = :#{#like.kind} "
        + "and r.params = :#{#like.params} and r.timeframe = :#{#like.timeframe} "
        + "and r.startDate = :#{#like.startDate} and r.endDate = :#{#like.endDate} "
        + "and r.initialCash = :#{#like.initialCash} and r.slippageBps = :#{#like.slippageBps} "
        + "and r.commission = :#{#like.commission} "
        + "and r.outOfSampleFraction = :#{#like.outOfSampleFraction} "
        + "order by r.createdAt desc, r.id desc")
    List<BacktestRun> findSameQuestion(@Param("userId") Long userId, @Param("like") BacktestRun like);

    /** The newest run of one symbol for the same question, on real prices, or nothing. */
    @Query("select r.id from BacktestRun r where r.userId = :userId and r.security.symbol = :symbol "
        + "and r.provider <> 'fake' and r.kind = :#{#like.kind} "
        + "and r.params = :#{#like.params} and r.timeframe = :#{#like.timeframe} "
        + "and r.startDate = :#{#like.startDate} and r.endDate = :#{#like.endDate} "
        + "and r.initialCash = :#{#like.initialCash} and r.slippageBps = :#{#like.slippageBps} "
        + "and r.commission = :#{#like.commission} "
        + "and r.outOfSampleFraction = :#{#like.outOfSampleFraction} "
        + "order by r.createdAt desc, r.id desc")
    List<Long> findAnswer(@Param("userId") Long userId, @Param("symbol") String symbol,
                          @Param("like") BacktestRun like, Pageable page);
}
