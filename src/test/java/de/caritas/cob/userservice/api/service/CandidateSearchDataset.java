package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;

/** Synthetic rows for the disposable MariaDB candidate benchmark. */
final class CandidateSearchDataset {
  static final long ACTIVE = 100000;
  static final long ARCHIVE = 200000;

  private final JdbcTemplate db;
  private int size;

  CandidateSearchDataset(JdbcTemplate db) {
    this.db = db;
    db.update(
        """
        insert into consultant
        (consultant_id, username, first_name, last_name, email, matrix_user_id, tenant_id)
        values
        ('reader','reader','Reader','Test','reader@example.invalid','@reader:test',7),
        ('narrow','narrow','Narrow','Test','narrow@example.invalid','@narrow:test',7),
        ('none','unassigned','None','Test','none@example.invalid','@none:test',7),
        ('local','localuser','Local','Visible','local@example.invalid','@local:test',7),
        ('other','hiddenuser','Hidden','Secret','other@example.invalid','@other:test',8)
        """);
    db.update(
        """
        insert into consultant_agency (id,consultant_id,agency_id,tenant_id)
        values (100001,'reader',1993,7),(100002,'narrow',1993,7),(100003,'none',1993,7)
        """);
    db.update(
        """
        insert into consultant_topic (id,consultant_id,agency_id,topic_id)
        values (100001,'reader',1993,1),(100002,'reader',1993,3),(100003,'narrow',1993,3)
        """);
  }

  void growTo(int n) {
    var codec = new UsernameTranscoder();
    db.batchUpdate(
        """
        insert into user (user_id,username,email,tenant_id)
        values (?,?,?,7)
        """,
        IntStream.range(size, n).boxed().toList(),
        500,
        (ps, i) -> {
          ps.setString(1, "ask" + i);
          ps.setString(2, codec.encodeUsername((i % 10 == 0 ? "restricted" : "asker") + i));
          ps.setString(3, "ask" + i + "@example.invalid");
        });
    for (long base : new long[] {ACTIVE, ARCHIVE}) {
      // Ten equal timestamps per block. The newest block comes first, ids break ties.
      db.update(
          """
          insert into session
            (id, user_id, consultant_id, consulting_type, postcode, agency_id, status,
             is_team_session, matrix_room_id, conversation_type, main_topic_id, tenant_id, update_date)
          select ?+seq,concat('ask',seq),if(seq%10=4,'other','local'),0,'12345',1993,
            if(?=1,4,if(seq%10=6,3,2)),seq%10=5,concat('!room',?+seq,':test'),
            if(seq%10 in (0,1),'INTERNAL_GROUP','AGENCY_COUNSELLING'),
            case when seq%10 in (2,3) then 2 when seq%100=9 then 3 else 1 end,
            7, timestampadd(second,seq div 10,'2026-01-01')
          from seq_0_to_9999 where seq>=? and seq<?
          """,
          base, base == ARCHIVE, base, size, n);
      db.update(
          """
          insert into session_topic (id,session_id,topic_id)
          select id,id,1 from session where id>=? and id<? and id%10=3
          """,
          base + size, base + n);
      db.update(
          """
          insert into chat (id,topic,initial_start_date,start_date,duration,is_repetitive,
           repeat_count,current_occurrence_index,timezone,modality,is_active,consultant_id_owner,
           matrix_room_id,appointment_room,members_only)
          select id,'restricted',update_date,update_date,60,0,1,0,'UTC','TEXT',0,'local',
           matrix_room_id,0,1 from session where id>=? and id<? and id%10=0
          """,
          base + size, base + n);
    }
    if (size == 0) {
      db.update(
          """
          insert into session (id,user_id,consultant_id,consulting_type,postcode,agency_id,status,
            main_topic_id,tenant_id)
          values (300001,'ask0','local',0,'12345',1993,2,1,8),
                 (300003,'ask0','local',0,'12345',1994,2,1,7)
          """);
    }
    size = n;
  }

  void addOwnCase() {
    db.update(
        """
        insert into session (id,user_id,consultant_id,consulting_type,postcode,agency_id,status,
          main_topic_id,tenant_id)
        values (300002,'ask0','reader',0,'12345',1993,2,1,7)
        """);
  }
}
