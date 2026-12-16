package dev.commerceflow.trade.infrastructure;

import java.nio.file.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Executes the operator's exact SQL file against real test databases. No repair. */
final class CoreAudit {
 static Map<String,Long> inspect(JdbcTemplate jdbc,PlatformTransactionManager manager) throws Exception {
  Path root=Path.of("").toAbsolutePath();
  while(root!=null && !Files.isRegularFile(root.resolve("scripts/sql/day28-trade-audit.sql")))root=root.getParent();
  if(root==null)throw new IllegalStateException("Core audit SQL not found");
  String sql=Files.readString(root.resolve("scripts/sql/day28-trade-audit.sql"));
  var tx=new TransactionTemplate(manager);tx.setReadOnly(true);tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  var rows=tx.execute(s->jdbc.queryForList(sql));assertEquals(10,rows.size());
  var result=new TreeMap<String,Long>();
  for(var row:rows){assertTrue(((Number)row.get("orders_observed")).longValue()>0,"Empty database is not acceptance evidence");
   result.put(row.get("check_name").toString(),((Number)row.get("violations")).longValue());}
  assertEquals(10,result.size());return result;
 }
 static void assertZero(JdbcTemplate jdbc,PlatformTransactionManager manager,String stage) throws Exception {
  var counts=inspect(jdbc,manager);assertTrue(counts.values().stream().allMatch(n->n==0),counts.toString());
  System.out.println("DAY28 AUDIT stage="+stage+" checks=10 violations=0 nonEmpty=true readOnlySnapshot=true");
 }
}
