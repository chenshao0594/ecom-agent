package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.ArrayList;

/** V1's unnamed global login constraint has different generated names on H2 and MySQL.
 * Keep account untouched as a migration snapshot. Membership and its business FKs retain their keys.
 */
public class V24__SeparateTenantUsers extends BaseJavaMigration {
    @Override public void migrate(Context context) throws SQLException {
        var connection=context.getConnection();
        var meta=connection.getMetaData();
        var keys=new ArrayList<String>();
        try (var rows=meta.getImportedKeys(connection.getCatalog(),connection.getSchema(),"membership")) {
            while (rows.next()) {
                if ("account".equalsIgnoreCase(rows.getString("PKTABLE_NAME"))
                        && "login".equalsIgnoreCase(rows.getString("FKCOLUMN_NAME")))
                    keys.add(rows.getString("FK_NAME"));
            }
        }
        if (keys.size()!=1) throw new SQLException("找不到唯一的旧账号外键");
        String quote=meta.getIdentifierQuoteString();
        String key=keys.getFirst().replace(quote,quote+quote);
        try (var statement=connection.createStatement()) {
            statement.execute("alter table membership drop foreign key "+quote+key+quote);
        }
    }
}
