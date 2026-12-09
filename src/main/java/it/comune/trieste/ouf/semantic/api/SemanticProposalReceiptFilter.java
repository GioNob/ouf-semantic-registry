package it.comune.trieste.ouf.semantic.api;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class SemanticProposalReceiptFilter extends OncePerRequestFilter {
  static final String VERIFIED=SemanticProposalReceiptFilter.class.getName()+".verified";
  private static final String IDEMPOTENCY_KEY="Idempotency-Key";
  private final SemanticProposalReceiptVerifier verifier;
  public SemanticProposalReceiptFilter(SemanticProposalReceiptVerifier verifier){this.verifier=verifier;}
  @Override protected boolean shouldNotFilter(HttpServletRequest request){
    return !request.getRequestURI().startsWith("/api/semantic/v1/proposal-commands/")
        ||(request.getHeader("X-OUF-Semantic-Proposal-Receipt")==null
          && !request.getRequestURI().equals("/api/semantic/v1/proposal-commands/adopt"));
  }
  @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws IOException,ServletException{
    final SemanticProposalReceiptVerifier.Verified verified;
    try{
      if(!"POST".equals(request.getMethod()))throw new SecurityException();
      int limit=SemanticProposalReceiptVerifier.maxBodyBytes(request.getRequestURI());
      if(request.getContentLengthLong()>limit)throw new SecurityException();
      byte[] body=request.getInputStream().readNBytes(limit+1);
      verified=verifier.verify(request.getHeader("X-OUF-Semantic-Proposal-Receipt"),request.getRequestURI(),body);
      if(verified.tableContext()!=null && request.getHeader(IDEMPOTENCY_KEY)!=null &&
          !verified.idempotencyKey().equals(request.getHeader(IDEMPOTENCY_KEY)))throw new SecurityException();
    }catch(SecurityException e){response.setStatus(403);response.setContentType("application/problem+json");response.getWriter().write("{\"code\":\"SEM_PROPOSAL_RECEIPT_INVALID\",\"status\":403}");return;}
    request.setAttribute(it.comune.trieste.ouf.authorization.ServletAuthorization.TRUSTED_PRINCIPAL,verified.principal());
    request.setAttribute(VERIFIED,verified);
    byte[] args=verified.arguments();
    chain.doFilter(new HttpServletRequestWrapper(request){
      @Override public Principal getUserPrincipal(){return verified.principal();}
      @Override public String getHeader(String name){
        return IDEMPOTENCY_KEY.equalsIgnoreCase(name)?verified.idempotencyKey():super.getHeader(name);
      }
      @Override public Enumeration<String> getHeaders(String name){
        return IDEMPOTENCY_KEY.equalsIgnoreCase(name)
            ?Collections.enumeration(List.of(verified.idempotencyKey())):super.getHeaders(name);
      }
      @Override public Enumeration<String> getHeaderNames(){
        var names=Collections.list(super.getHeaderNames());
        names.removeIf(IDEMPOTENCY_KEY::equalsIgnoreCase);
        names.add(IDEMPOTENCY_KEY);
        return Collections.enumeration(names);
      }
      @Override public int getContentLength(){return args.length;}
      @Override public long getContentLengthLong(){return args.length;}
      @Override public BufferedReader getReader(){return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(args),StandardCharsets.UTF_8));}
      @Override public ServletInputStream getInputStream(){
        var bytes=new ByteArrayInputStream(args);
        return new ServletInputStream(){public int read(){return bytes.read();}public boolean isFinished(){return bytes.available()==0;}public boolean isReady(){return true;}public void setReadListener(ReadListener listener){throw new UnsupportedOperationException();}};
      }
    },response);
  }
}
