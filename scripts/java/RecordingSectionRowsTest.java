package app.smallthingz.nativecomponents.reverb;

import java.util.ArrayList;
import java.util.List;

/** Plain-JDK regression for the actual package-private policy. No Android/runtime model. */
public final class RecordingSectionRowsTest {
    private static int assertions;
    private static final class Row {
        final String id, kind; final int group;
        Row(String id, String kind, int group) { this.id=id; this.kind=kind; this.group=group; }
    }
    private static Row r(String id, String kind, int group) { return new Row(id,kind,group); }
    private static void yes(boolean value, String reason) {
        assertions++; if (!value) throw new AssertionError(reason);
    }
    private static void equal(int expected, int actual, String reason) {
        assertions++; if (expected != actual) throw new AssertionError(reason+": "+actual+" != "+expected);
    }
    private static void accepted(List<Row> rows) {
        int state=0, count=0, previousGroup=0;
        for (Row row:rows) {
            yes(!ReverbRecordingSectionSpan.rowsComplete(state), "premature completion");
            int next=ReverbRecordingSectionSpan.rowStep(state,row.id,row.kind);
            yes(next>0,"producer row rejected: "+row.id);
            equal(row.group,ReverbRecordingSectionSpan.rowGroup(next),"composite: "+row.id);
            if (row.group != previousGroup) {
                boolean divided = row.group != 8 && (row.group >= 4 || count > 0);
                yes(divided == ReverbRecordingSectionSpan.rowDividerTop(row.group,count>0),"divider: "+row.id);
                previousGroup=row.group; count++;
            }
            state=next;
        }
        yes(count<=8,"bounded row count");
        yes(ReverbRecordingSectionSpan.rowsComplete(state),"missing terminal auto-start");
    }
    private static void currentPublisherCombinations() {
        Row[] choices={r("choice.channels","settings-dropdown",1),r("choice.sample","settings-dropdown",2),
            r("choice.rate","settings-dropdown",2),r("choice.source","settings-dropdown",3),r("choice.route","settings-dropdown",3)};
        for(int mask=0;mask<32;mask++) for(int slider=0;slider<2;slider++)
        for(int body=0;body<2;body++) for(int raw=0;raw<3;raw++)
        for(int status=0;status<3;status++) for(int failure=0;failure<2;failure++)
        for(int duration=0;duration<3;duration++) {
            if(body==0 && (raw!=0 || status!=0 || failure!=0)) continue;
            List<Row> rows=new ArrayList<>();
            for(int i=0;i<choices.length;i++) if((mask&(1<<i))!=0) rows.add(choices[i]);
            rows.add(r("flac","toggle",4));
            // Also represents the retained, fading slider after FLAC is unchecked: still one row.
            if(slider!=0) rows.add(r("compression.level.1","compression-slider",4));
            rows.add(r("silence","toggle",5));
            if(body!=0) {
                rows.add(r("curve.graph","settings-curve",5));
                rows.add(r("calibration.press","settings-calibration",5));
                rows.add(r("clearance.fit","settings-clearance",5));
                if(raw!=0) rows.add(r("clearance","edit",5));
                if(raw==2) rows.add(r("clearance.error","text",5));
                if(status!=0) rows.add(r(status==1?"calibration.elapsed":"calibration.unavailable","text",5));
                if(failure!=0) rows.add(r("calibration.error","text",5));
            }
            rows.add(r("quick.save","toggle",6));
            if(duration!=0) rows.add(r("quick.duration","settings-duration",6));
            if(duration==2) rows.add(r("quick.duration.error","text",6));
            rows.add(r("restart.auto","toggle",7));
            accepted(rows);
        }
    }
    private static void rejected(int state,String id,String kind) {
        equal(-1,ReverbRecordingSectionSpan.rowStep(state,id,kind),"invalid sequence: "+state+"/"+id);
    }
    private static void missingAnchorsAndCrossedRows() {
        rejected(0,"silence","toggle"); rejected(6,"quick.save","toggle");
        rejected(8,"restart.auto","toggle"); rejected(9,"quick.save","toggle");
        rejected(10,"quick.save","toggle"); rejected(8,"clearance.fit","settings-clearance");
        rejected(11,"clearance.error","text"); rejected(16,"quick.duration.error","text");
        rejected(14,"calibration.unavailable","text"); rejected(14,"calibration.elapsed","text");
        rejected(3,"choice.sample","settings-dropdown"); rejected(5,"choice.source","settings-dropdown");
        rejected(6,"flac","toggle"); rejected(7,"compression.level.other","compression-slider");
        rejected(19,"choice.channels","settings-dropdown");
        rejected(6,"compression.level.","compression-slider"); rejected(6,"compression.level","compression-slider");
        rejected(6,"elsewhere","compression-slider"); rejected(-1,"flac","toggle");
        rejected(Integer.MAX_VALUE,"flac","toggle"); rejected(0,null,"toggle"); rejected(0,"flac",null);
        // A different warning key is not an alias for the exact publisher.
        rejected(7,"compression.warning","text");
    }
    private static void exactKindsAndTerminal() {
        String[] ids={"choice.channels","choice.sample","choice.rate","choice.source","choice.route","flac",
            "compression.level.1","silence","curve.graph","calibration.press","clearance.fit","clearance",
            "clearance.error","calibration.elapsed","calibration.error","quick.save","quick.duration","quick.duration.error","restart.auto"};
        String[] kinds={"settings-dropdown","settings-dropdown","settings-dropdown","settings-dropdown","settings-dropdown","toggle",
            "compression-slider","toggle","settings-curve","settings-calibration","settings-clearance","edit",
            "text","text","text","toggle","settings-duration","text","toggle"};
        for(int i=0;i<ids.length;i++) {
            equal(i+1,ReverbRecordingSectionSpan.rowStep(i,ids[i],kinds[i]),"full producer rank");
            rejected(i,ids[i],"wrong-kind");
            yes(!ReverbRecordingSectionSpan.rowsComplete(i),"incomplete prefix");
        }
        yes(ReverbRecordingSectionSpan.rowsComplete(19),"terminal prefix");
        yes(!ReverbRecordingSectionSpan.rowsComplete(20),"warning is not terminal");
        equal(-1,ReverbRecordingSectionSpan.rowGroup(0),"unknown group");
        equal(8,ReverbRecordingSectionSpan.rowGroup(20),"warning group");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(0,true),"unknown divider");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(8,true),"warning stays undivided");
        yes(ReverbRecordingSectionSpan.rowDividerTop(4,false),"compression top even without choices");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(2,false),"first sample pair not divided");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(3,false),"first input pair not divided");
    }
    private static void warningBranch() {
        for (int mask=0;mask<32;mask++) for (int slider=0;slider<2;slider++) {
            List<Row> rows=new ArrayList<>();
            Row[] choices={r("choice.channels","settings-dropdown",1),r("choice.sample","settings-dropdown",2),
                r("choice.rate","settings-dropdown",2),r("choice.source","settings-dropdown",3),r("choice.route","settings-dropdown",3)};
            for(int i=0;i<choices.length;i++) if((mask&(1<<i))!=0) rows.add(choices[i]);
            rows.add(r("flac","toggle",4));
            if(slider!=0) rows.add(r("compression.level.1","compression-slider",4));
            rows.add(r("flac.warning","text",8));
            rows.add(r("silence","toggle",5));
            rows.add(r("quick.save","toggle",6));
            rows.add(r("restart.auto","toggle",7));
            accepted(rows);
        }
        for(int state=-1;state<=22;state++) {
            equal(state==6||state==7?20:-1,ReverbRecordingSectionSpan.rowStep(state,"flac.warning","text"),"warning admission");
            rejected(state,"flac.warning","heading");
            rejected(state,"flac.warning","button");
        }
        equal(8,ReverbRecordingSectionSpan.rowStep(20,"silence","toggle"),"warning ends at silence");
        rejected(20,"silence","text"); rejected(20,"quick.save","toggle");
        rejected(20,"compression.level.1","compression-slider"); rejected(20,null,null);
        equal(8,ReverbRecordingSectionSpan.rowGroup(20),"distinct warning composite");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(8,false),"no first warning divider");
        yes(!ReverbRecordingSectionSpan.rowDividerTop(8,true),"no warning top divider");
        yes(ReverbRecordingSectionSpan.rowDividerTop(5,true),"silence keeps its own divider");
        yes(!ReverbRecordingSectionSpan.rowsComplete(20),"warning cannot finish the section");
    }
    public static void main(String[] args) {
        if (args.length == 1 && "warning".equals(args[0])) {
            warningBranch();
            System.out.println("RecordingSectionRowsTest WARNING PASS assertions="+assertions);
            return;
        }
        currentPublisherCombinations(); missingAnchorsAndCrossedRows(); exactKindsAndTerminal();
        System.out.println("RecordingSectionRowsTest PASS assertions="+assertions);
    }
}
