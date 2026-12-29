package dev.tokenfuse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named="TOKENFUSE_TEST_DATABASE",matches="isolated")
@Transactional
class RecoveryTest {
    @Autowired Registry registry;
    @Autowired Ledger ledger;
    @Autowired Dispatch dispatch;
    @Autowired JdbcTemplate db;
    @org.springframework.beans.factory.annotation.Value("${STUB_URL}") String stub;

    @Test void terminalTransitionsAndStaleReceiptsAreIdempotent() {
        var owner=new Access.User("care","OPERATOR",true);
        String provider=registry.create(owner,new Registry.Provider("test",stub,"test")).get("id");
        var policy=new Registry.Policy("test",provider,true,0,0,0,"BLOCK","deepseek-chat",
                "qwen-turbo",true,"primary","secondary",1,true);
        var line=registry.issue(owner,policy);
        String id=line.get("id");
        for (int i=0;i<4;i++) {
            var ticket=ledger.start(line.get("plainSubKey"),"test",UUID.randomUUID().toString(),64,500);
            ledger.finish(id,ticket.id(),new Ledger.Usage(1000,500),"BAD_JSON");
            ledger.finish(id,ticket.id(),null,"EXPIRED");
        }
        assertEquals(4,db.queryForObject("SELECT hits FROM incident WHERE line_id=?",Integer.class,id));
        assertEquals(24000,db.queryForObject("SELECT SUM(cost) FROM model_call WHERE line_id=?",Long.class,id));
        String job=db.queryForObject("SELECT id FROM delivery WHERE line_id=?",String.class,id);
        db.update("UPDATE delivery SET status='SENDING',batch='new' WHERE id=?",job);
        dispatch.receipt(job,"old",1,false);
        assertEquals("SENDING",status(job));
        dispatch.receipt(job,"new",2,true);
        dispatch.receipt(job,"old",1,false);
        assertEquals("DELIVERED",status(job));
    }

    @Test void abandonedRequestRetainsReservation() {
        var user=new Access.User("sales","OPERATOR",true);
        String provider=registry.create(user,new Registry.Provider("test",stub,"test")).get("id");
        var line=registry.issue(user,new Registry.Policy("test",provider,true,6000,0,0,"BLOCK",
                "deepseek-chat","qwen-turbo",false,"primary","secondary",1,true));
        String token=line.get("plainSubKey");
        var ticket=ledger.start(token,"user","first",50,500);
        db.update("UPDATE model_call SET started=? WHERE id=?",System.currentTimeMillis()-181000,ticket.id());
        dispatch.recover(System.currentTimeMillis());
        assertEquals("REVIEW",db.queryForObject("SELECT state FROM model_call WHERE id=?",String.class,ticket.id()));
        assertNull(db.queryForObject("SELECT cost FROM model_call WHERE id=?",Long.class,ticket.id()));
    }

    private String status(String id) {
        return db.queryForObject("SELECT status FROM delivery WHERE id=?",String.class,id);
    }
}
