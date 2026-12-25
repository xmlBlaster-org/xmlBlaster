/*------------------------------------------------------------------------------
Name:      TestJmsAdmin.java
Project:   xmlBlaster.org
Copyright: xmlBlaster.org, see xmlBlaster-LICENSE file
------------------------------------------------------------------------------*/
package org.xmlBlaster.test.jms;

import java.util.Hashtable;

import org.custommonkey.xmlunit.XMLTestCase;
import org.custommonkey.xmlunit.XMLUnit;

import javax.naming.InitialContext;
import javax.naming.NamingException;

import org.apache.naming.NamingService;
import java.util.logging.Logger;
import java.util.logging.Level;
import org.xmlBlaster.util.Global;

import org.xmlBlaster.client.qos.ConnectQos;
import org.xmlBlaster.jms.XBConnectionFactory;
import org.xmlBlaster.jms.XBPropertyNames;
import org.xmlBlaster.jms.XBDestination;

/**
 * Test JmsAdmin. 
 * <p />
 * All methods starting with 'test' and without arguments are invoked automatically
 * <p />
 * Invoke: java -Djava.compiler= junit.textui.TestRunner -noloading org.xmlBlaster.test.classtest.TestJmsAdmin
 * @see org.xmlBlaster.util.qos.ConnectQosData
 * @see <a href="http://www.xmlBlaster.org/xmlBlaster/doc/requirements/jms.html" target="others">the jms requirement</a>
 * @author <a href="mailto:michele@laghi.eu">Michele Laghi</a>
 */
public class TestJmsAdmin extends XMLTestCase {
   private final static String CONNECTION_FACTORY = "connectionFactory";
   private final static String TOPIC = "jmsAdmin";
   protected Global glob;
   private static Logger log = Logger.getLogger(TestJmsAdmin.class.getName());
   
   private String[] args;
   private NamingService namingService;
   private String oldInitialContextFactory;
   private String oldUrlPkgPrefixes;
   private Hashtable env;
   private ConnectQos qos;
   
   
   public TestJmsAdmin(String name) throws Exception {
      super(name);
      XMLUnit.setIgnoreWhitespace(true);

      this.qos = new ConnectQos(this.glob);
      this.qos.addClientProperty("one", "1");
      this.qos.setPersistent(true);
      this.qos.setMaxSessions(100000);
      this.env = new Hashtable();
      this.env.put(XBPropertyNames.CONNECT_QOS, qos.serialize());
   
   }

   /** Starts the in-memory JNDI naming service, needed by each test */
   private void startNamingService() {
      this.oldInitialContextFactory = System.getProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY);
      this.oldUrlPkgPrefixes = System.getProperty(javax.naming.Context.URL_PKG_PREFIXES);
      try {
         this.namingService = new NamingService();
         this.namingService.start();
      }
      catch (Exception ex) {
         ex.printStackTrace();
         assertTrue("exception in setUp when starting naming service", false);
      }
   }

   /**
    * Stops the naming service, call it after unbinding.
    * NamingService.stop() sets unset JNDI system properties to "" which breaks a following start(),
    * so we restore them exactly as they were before startNamingService().
    */
   private void stopNamingService() {
      if (this.namingService != null) {
         this.namingService.stop();
         this.namingService = null;
      }
      restoreSystemProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY, this.oldInitialContextFactory);
      restoreSystemProperty(javax.naming.Context.URL_PKG_PREFIXES, this.oldUrlPkgPrefixes);
   }

   private static void restoreSystemProperty(String key, String value) {
      if (value == null)
         System.clearProperty(key);
      else
         System.setProperty(key, value);
   }

   public void prepare(String[] args) {
      //this.args = args;
      this.glob = new Global(args);
   }

   protected void setUp() {
      this.glob = Global.instance();
      startNamingService();

      adminJmsStart();
   }

   protected void tearDown() {
      try {
         InitialContext ctx = new InitialContext(this.env);
         ctx.unbind(CONNECTION_FACTORY);
         ctx.unbind(TOPIC);
      }
      catch (NamingException ex) {
         ex.printStackTrace();
         assertTrue("exception when unbinding", false);
      }
      finally {
         stopNamingService();
      }
   }
   
   protected void adminJmsStart() {
      try {
         // System.setProperty("java.naming.factory.initial", "org.apache.naming.modules.memory.MemoryURLContextFactory");
         // System.setProperty("java.naming.factory.url.pkgs", "org.apache.naming.modules");
         InitialContext ctx = new InitialContext(this.env);
         ctx.bind(CONNECTION_FACTORY, new XBConnectionFactory(null, this.args, false));            
         ctx.bind(TOPIC, new XBDestination(TOPIC, null, false));
      }
      catch (NamingException ex) {
         ex.printStackTrace();
         assertTrue("exception occured in testJndi", false);
      }
      catch (Exception ex) {
         ex.printStackTrace();
         assertTrue("exception when starting naming service", false);
      }
   }
   
   /**
    * Checks if the connectQos passed to the initial context also reaches the ConnectionFactrory correcty
    *
    */
   public void testConnectionFactory() {
      try {

         InitialContext ctx = new InitialContext(this.env);
         XBConnectionFactory factory = (XBConnectionFactory)ctx.lookup(CONNECTION_FACTORY);
         ConnectQos qos1 = factory.getConnectQos();
         String original = qos.serialize();
         String context = qos1.serialize();

         //if (log.isLoggable(Level.FINE)) { always log this
            System.out.println("--------------------------------------");
            System.out.println(qos.serialize());
            System.out.println("--------------------------------------");
            System.out.println(qos1.serialize());
            System.out.println("--------------------------------------");
         //}

         if (original.trim().startsWith("{")) {
               // JSON → compare as plain strings HACK: this might be a bit more error prone
            assertEquals(original, context);
        } else {
             // XML → use XML-aware comparison
             assertXMLEqual(qos.serialize(), qos1.serialize());
        }
      }
      catch (Exception ex) {
         ex.printStackTrace();
         assertTrue("naming exception", false);
      }
   }

   /**
    * <pre>
    *  java org.xmlBlaster.test.classtest.TestJmsAdmin
    * </pre>
    */
   public static void main(String args[])
   {
      try {
         TestJmsAdmin test = new TestJmsAdmin("TestJmsAdmin");
         test.prepare(args);
         test.setUp();
         test.testConnectionFactory();
         test.tearDown();
      }
      catch (Exception e) {
         System.out.println("TEST FAILED: " + e.toString());
      }
   }
}
