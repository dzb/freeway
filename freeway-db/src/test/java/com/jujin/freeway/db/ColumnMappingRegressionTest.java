package com.jujin.freeway.db;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.dialect.H2Dialect;
import com.jujin.freeway.db.dialect.MySqlDialect;
import com.jujin.freeway.db.dialect.SqliteDialect;
import com.jujin.freeway.db.schema.Column;
import com.jujin.freeway.db.schema.Generated;
import com.jujin.freeway.db.schema.Id;
import com.jujin.freeway.db.schema.SchemaGenerator;
import com.jujin.freeway.db.schema.Table;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ColumnMappingRegressionTest {

    @Table("large_keys")
    record LargeKey(@Id BigInteger id) {}
    @Table("letters")
    record Letter(char initial, Character suffix) {}
    record State(@Column(type = "ENUM('new','Ready')") String state) {}
    record MisplacedIdentity(@Id long id, @Generated long sequence) {}
    record Renamed(@Column(" external_id ") long value) {}
    record Quoted(@Column("code") String lower, @Column("CODE") String upper) {}

    private static Database open() {
        var pool = PoolConfig.defaults("jdbc:h2:mem:" + UUID.randomUUID(), "sa", "");
        return Database.create(Database.Wiring.defaults(pool).withDialect(new H2Dialect()));
    }

    @Test
    void bigIntegerRetainsThirtyEightIntegerDigits() {
        var id = new BigInteger("12345678901234567890123456789012345678");
        try (var db = open()) {
            db.execute(new SchemaGenerator(db.dialect()).generate(LargeKey.class));
            db.execute("INSERT INTO large_keys VALUES (?)", id);
            assertEquals(id, db.query("SELECT id FROM large_keys").one(BigInteger.class).orElseThrow());
        }
    }

    @Test
    void primitiveAndBoxedCharacterColumnsRoundTrip() {
        try (var db = open()) {
            db.execute(new SchemaGenerator(db.dialect()).generate(Letter.class));
            db.execute("INSERT INTO letters VALUES (?, ?)", 'A', '中');
            assertEquals(new Letter('A', '中'), db.query("SELECT * FROM letters").one(Letter.class).orElseThrow());
        }
    }

    @Test
    void explicitEnumTypePreservesLiteralCase() {
        var ddl = new SchemaGenerator(new MySqlDialect()).generate(State.class);
        assertTrue(ddl.contains("ENUM('new','Ready')"), ddl);
    }

    @Test
    void sqliteRejectsGeneratedColumnSeparateFromPrimaryKey() {
        var generator = new SchemaGenerator(new SqliteDialect());
        assertThrows(IllegalArgumentException.class, () -> generator.generate(MisplacedIdentity.class));
    }

    @Test
    void annotatedReaderUsesSameTrimmedNameAsSchema() {
        try (var db = open()) {
            db.execute(new SchemaGenerator(db.dialect()).generate(Renamed.class));
            db.execute("INSERT INTO renamed (external_id) VALUES (?)", 42);
            assertEquals(new Renamed(42), db.query("SELECT * FROM renamed").one(Renamed.class).orElseThrow());
        }
    }

    @Test
    void explicitColumnNamesDistinguishQuotedAliases() {
        try (var db = open()) {
            assertEquals(new Quoted("lower", "upper"), db.query(
                "SELECT 'upper' AS \"CODE\", 'lower' AS \"code\"").one(Quoted.class).orElseThrow());
        }
    }

    @Test
    void exactNullColumnHasPrecedenceOverDifferentCase() {
        var values = new LinkedHashMap<String, Object>();
        values.put("Code", null);
        values.put("code", 7);
        var row = new Row(values, new CoercerDefault());
        assertNull(row.raw("Code"));
        assertEquals(7, row.raw("code"));
        assertEquals(7, row.raw("CODE"));
    }
}
