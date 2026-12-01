package sa.uet.digitalwallet_system.platform.observability;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Bounded causal stack without exception messages, suppressed payloads, arguments or raw Throwable logging. */
public final class SafeExceptionDiagnostic {
    public static String render(Throwable failure) {
        var result=new StringBuilder(); Set<Throwable> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        int causes=0;
        while(failure!=null&&causes++<8&&seen.add(failure)) {
            if(!result.isEmpty()) result.append(" causedBy ");
            result.append(failure.getClass().getName());
            if(failure instanceof java.sql.SQLException sql) {
                String state=sql.getSQLState();
                if(state!=null&&state.matches("[A-Z0-9]{5}")) result.append(" state=").append(state);
                result.append(" vendor=").append(sql.getErrorCode());
            }
            var frames=failure.getStackTrace();
            for(int i=0;i<Math.min(frames.length,24);i++) {
                var f=frames[i];
                result.append("\n at ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':').append(f.getLineNumber());
            }
            failure=failure.getCause();
            if(result.length()>16_384) { result.setLength(16_384); break; }
        }
        return result.toString();
    }
    private SafeExceptionDiagnostic() {}
}
