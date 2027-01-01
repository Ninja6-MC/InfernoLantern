package com.ninja6.infernolantern.repository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignMigrationTest {
    @TempDir Path directory;

    @Test void nativeSchemaSixRetainsReleasedChecksums() {
        var released = java.util.List.of(
                "0764c223982d3103cea0088c05e8d877225f448b9b25f3be9bccb0b6498c8257",
                "6b328ddb2114c183cf405b98390af56a3d1de99330e736b33816f0010185704f",
                "01ecc9f1d6780c3d027627e1819882aa8e66f56f32d78827874ad6aba9a57508",
                "b81762ed1b0756525fece9136f9bd5297bc22e62fb047d76a3a0d595975b87e2",
                "0d34e184b71e1ac946e912474022ba67b07e8b147eb8fa31ce91e581ed0a96af");
        for (int index = 0; index < released.size(); index++) {
            assertEquals(released.get(index), Schema.checksum(index + 1));
        }
    }

    @Test void schemaFourMigratesWithoutAdoptingLegacyAward() throws Exception {
        var file=directory.resolve("schema-four.db");
        var id=UUID.randomUUID();
        var recipient=UUID.randomUUID();
        try(var connection=PrivateSqlite.open(file);var statement=connection.createStatement()){
            statement.execute("CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY,checksum TEXT NOT NULL)");
            for(int version=1;version<=4;version++){
                for(String sql:Schema.MIGRATIONS.get(version-1))statement.execute(sql);
                statement.execute("INSERT INTO schema_migrations VALUES("+version+",'"+Schema.checksum(version)+"')");
            }
            statement.execute("PRAGMA application_id="+Schema.APPLICATION_ID);
            statement.execute("PRAGMA user_version=4");
            statement.execute("INSERT INTO variants VALUES('legacy',0,'ACTIVE',1,'legacy definition',0)");
            try(var insert=connection.prepareStatement("INSERT INTO awards VALUES(?,'legacy-source',?,'legacy',4,'PENDING',0,1)")){
                insert.setString(1,id.toString());
                insert.setString(2,recipient.toString());
                assertEquals(1,insert.executeUpdate());
            }
        }
        var repository=SqliteRepository.open(file,32).get(10,TimeUnit.SECONDS);
        try{
            assertEquals(new Award(id,"legacy-source",recipient,"legacy",4,AwardStatus.PENDING,0),
                    repository.award(id).get(10,TimeUnit.SECONDS).orElseThrow());
            assertTrue(repository.campaignAward(id).get(10,TimeUnit.SECONDS).isEmpty());
            assertEquals(List.of(),repository.pendingCampaignAwards(recipient,null,4).get(10,TimeUnit.SECONDS));
        }finally{
            repository.closeAsync().get(10,TimeUnit.SECONDS);
        }
        try(var connection=PrivateSqlite.open(file)){
            assertEquals(Schema.VERSION,Schema.pragma(connection,"user_version"));
        }
    }
}
