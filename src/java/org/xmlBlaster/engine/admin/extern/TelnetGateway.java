/*------------------------------------------------------------------------------
Name:      TelnetGateway.java
Project:   xmlBlaster.org
Copyright: xmlBlaster.org, see xmlBlaster-LICENSE file
Comment:   Main manager class for administrative commands
------------------------------------------------------------------------------*/
package org.xmlBlaster.engine.admin.extern;

import java.util.logging.Logger;
import java.util.logging.Level;
import org.xmlBlaster.util.XmlBlasterException;
import org.xmlBlaster.engine.ServerScope;
import org.xmlBlaster.engine.admin.CommandManager;
import org.xmlBlaster.engine.admin.I_ExternGateway;
import org.xmlBlaster.engine.admin.SetReturn;
import org.xmlBlaster.engine.qos.AddressServer;
import org.xmlBlaster.engine.qos.ConnectQosServer;
import org.xmlBlaster.engine.qos.ConnectReturnQosServer;
import org.xmlBlaster.util.Global;
import org.xmlBlaster.util.MsgUnit;
import org.xmlBlaster.util.QosFormatEnum;
import org.xmlBlaster.util.Timestamp;
import org.xmlBlaster.util.I_Timeout;
import org.xmlBlaster.util.def.ErrorCode;
import org.xmlBlaster.util.key.QueryKeyData;
import org.xmlBlaster.util.qos.DisconnectQosData;

import java.util.ArrayList;
import java.util.List;
import java.util.StringTokenizer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Reader;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * The gateway from outside telnet connections to inside CommandManager.
 * <p />
 * The instance created by CommandManager (the bootstrap instance) listens on the telnet port,
 * every accepted telnet connection gets its own instance with its own login and its own thread.
 * <p />
 * @author xmlBlaster@marcelruff.info
 * @since 0.79f
 * @see <a href="http://www.xmlBlaster.org/xmlBlaster/doc/requirements/admin.telnet.html">admin.telnet requirement</a>
 * @see <a href="http://www.xmlBlaster.org/xmlBlaster/doc/requirements/admin.commands.html">admin.commands requirement</a>
 */
public final class TelnetGateway implements I_ExternGateway, I_Timeout
{
   private String ME;
   private ServerScope glob;
   private static Logger log = Logger.getLogger(TelnetGateway.class.getName());
   private CommandManager commandManager;
   private int port;
   private final String CRLF = "\r\n";
   private static int instanceCounter = 0;

   /** Protects against a client which sends endless data without a line end */
   private static final int MAX_LINE_LENGTH = 100000;

   private boolean isLogin = false;
   private ConnectReturnQosServer connectRetQos;
   private String loginName = "";
   private String sessionId;

   private Timestamp timerKey;
   private long sessionTimeout = 3600000L; // autologout after 1 hour

   private AddressServer addressServer;

   private String lastCommand = "";

   // Used by the bootstrap instance only:
   private ServerSocket serverSocket;
   /** The open telnet connections, the index is used by the 'who' and 'close n' commands */
   private final List<TelnetGateway> connections = new ArrayList<TelnetGateway>();
   private boolean isShutdown = false; // guarded by connections

   // Used by the instance of a telnet connection only:
   /** The bootstrap instance which created us, null if we are the bootstrap instance */
   private TelnetGateway bootstrap;
   private Socket socket;
   private Reader in;
   private PrintWriter out;
   /** Echo the received characters back to the client (for windows telnet) */
   private boolean echo = true;
   /** Show the prompt before reading the next command */
   private boolean prompt = true;

   /**
    * Default port to access xmlBlaster with telnet for administration (2702).
    */
   public static final int TELNET_PORT = 2702;

   public TelnetGateway() {
      instanceCounter++;
   }

   /**
    * Creates the remote console server.
    * <p />
    * Is called by CommandManager on startup
    * @return true if started and active
    */
   public boolean initialize(ServerScope glob, CommandManager commandManager) throws XmlBlasterException {
      initializeVariables(glob, commandManager, true);
      return initListener();
   }

   /**
    * @param isBootstrap The first instance has no timer set
    * @return true if started and active
    */
   private boolean initializeVariables(ServerScope glob, CommandManager commandManager, boolean isBootstrap) {
      this.glob = glob;

      this.ME = "TelnetGateway" + instanceCounter + this.glob.getLogPrefixDashed();
      this.commandManager = commandManager;
      this.sessionTimeout = glob.getProperty().get("admin.remoteconsole.sessionTimeout", sessionTimeout);
      this.sessionTimeout = glob.getProperty().get("admin.remoteconsole.sessionTimeout[" + glob.getId() + "]", sessionTimeout);
      this.port = glob.getProperty().get("admin.remoteconsole.port", TELNET_PORT); // 0 == off
      this.port = glob.getProperty().get("admin.remoteconsole.port[" + glob.getId() + "]", this.port);
      if (this.port <= 1000) {
         if (log.isLoggable(Level.FINE)) log.fine("No telnet gateway configured, port=" + port + " try '-admin.remoteconsole.port " + TELNET_PORT + "' if you want one");
         return false;
      }

      if (!isBootstrap) { // Ignore the first bootstrap instance
         if (sessionTimeout > 0L) {
            log.info("New connection from telnet client accepted, session timeout is " + Timestamp.millisToNice(sessionTimeout));
            timerKey = glob.getTelnetSessionTimer().addTimeoutListener(this, sessionTimeout, null);
         }
         else
            log.info("Session for " + loginName + " lasts forever, requested expiry timer was 0");
      }
      return true;
   }

   private synchronized void stopTimer() {
      if (this.timerKey != null && glob.hasTelnetSessionTimer()) {
         this.glob.getTelnetSessionTimer().removeTimeoutListener(this.timerKey);
         this.timerKey = null;
      }
   }

   /**
    * We are notified when this session expires.
    * @param userData You get bounced back your userData which you passed
    *                 with Timeout.addTimeoutListener()
    */
   public final void timeout(Object userData)
   {
      synchronized (this) {
         timerKey = null;
         if (isLogin)
            log.warning("Session timeout " + Timestamp.millisToNice(sessionTimeout) + " for telnet client " + loginName + " occurred, autologout.");
         else
            log.warning("Session timeout " + Timestamp.millisToNice(sessionTimeout) + " for not authorized telnet client occurred, autologout.");
      }
      //disconnect(); This happens automatically in Authenticate.java at the same time
      connectRetQos = null;
      closeSocket("Autologout, bye.");
   }

   private synchronized void disconnect() {
      if (isLogin) {
         if (connectRetQos != null) {
            try {
               QosFormatEnum connectionQosFormat = connectRetQos.getData() == null ? null : connectRetQos.getData().getConnectionQosFormat();
               DisconnectQosData qos = new DisconnectQosData(glob, glob.getDisconnectQosFactory(connectionQosFormat));
               glob.getAuthenticate().disconnect(this.addressServer, connectRetQos.getSecretSessionId(), qos.serialize());
            }
            catch (org.xmlBlaster.util.XmlBlasterException e) {
               log.warning(e.getMessage());
            }
            log.info("Logout of '" + loginName + "', telnet connection destroyed");
            connectRetQos = null;
         }
         else
            log.info("Connection from not authorized telnet client destroyed");
      }
      isLogin = false;
   }

   private boolean initListener() throws XmlBlasterException {
      if (this.port > 1000) {
         createRemoteConsole(port);
         log.info("Started remote console server for administration, try 'telnet " + glob.getLocalIP() + " " + port + "' to access it and type 'help'.");
         return true;
      }

      if (log.isLoggable(Level.FINE)) log.fine("No telnet gateway configured, port=" + port + " try '-admin.remoteconsole.port " + TELNET_PORT + "' if you want one");
      return false;
   }

   /**
    * Creates a server which is accessible with telnet.
    * This allows you to access xmlBlaster and query for example the free memory:
    * <pre>
    *  telnet 192.168.1.2 2702
    *  mem
    * </pre>
    * Enter 'help' for all available commands.
    */
   private void createRemoteConsole(int port) throws XmlBlasterException {
      if (port > 1000) {
         try {
            this.serverSocket = new ServerSocket(port);
         } catch (IOException e) {
            if (log.isLoggable(Level.FINE)) log.fine("Initializing of remote console on port=" + port + " failed:" + e.toString());
            throw new XmlBlasterException(glob, ErrorCode.INTERNAL_UNKNOWN, ME, "Initializing of remote telnet console on port=" + port + " failed:" + e.toString());
         }
         Thread listener = new Thread(this::acceptConnections, "XmlBlaster.TelnetListener");
         listener.setDaemon(true);
         listener.start();
      }
   }

   /**
    * The thread of the bootstrap instance: Accepts telnet connections until shutdown() closes the server socket.
    */
   private void acceptConnections() {
      ServerSocket server = this.serverSocket;
      while (!server.isClosed()) {
         Socket client;
         try {
            client = server.accept();
         }
         catch (IOException e) {
            if (server.isClosed())
               break; // shutdown
            log.warning("Accepting a telnet connection on port " + port + " failed: " + e.toString());
            try { Thread.sleep(1000); } catch (InterruptedException ie) { break; } // Avoid busy looping on e.g. 'Too many open files'
            continue;
         }
         startConnection(client);
      }
      if (log.isLoggable(Level.FINE)) log.fine("Telnet listener on port " + port + " stopped");
   }

   /**
    * Creates the instance for a new telnet connection and starts its thread.
    */
   private void startConnection(Socket client) {
      TelnetGateway telnetGateway = new TelnetGateway();
      telnetGateway.bootstrap = this;
      telnetGateway.socket = client;
      try {
         telnetGateway.in = new BufferedReader(new InputStreamReader(client.getInputStream()));
         telnetGateway.out = new PrintWriter(client.getOutputStream(), true);
      }
      catch (IOException e) {
         log.warning("Opening the telnet connection from " + client.getRemoteSocketAddress() + " failed: " + e.toString());
         telnetGateway.closeSocket(null);
         return;
      }
      synchronized (this.connections) {
         // Under the lock: shutdown() must not miss the session timer of a new connection
         if (this.isShutdown) {
            telnetGateway.closeSocket("XmlBlaster server is shutting down, bye.");
            return;
         }
         telnetGateway.initializeVariables(glob, commandManager, false);
         this.connections.add(telnetGateway);
      }
      Thread thread = new Thread(telnetGateway::serve, "XmlBlaster.TelnetConnection-" + client.getRemoteSocketAddress());
      thread.setDaemon(true);
      thread.start();
   }

   /**
    * The thread of a telnet connection: Reads and executes the commands until the client
    * closes the connection, sends 'quit', or the connection is closed by us.
    */
   private void serve() {
      try {
         while (true) {
            if (this.prompt) {
               this.out.print(this.socket.getLocalAddress().getHostAddress() + " << ");
               this.out.flush();
            }
            String line = readLine();
            if (line == null)
               break; // The client has closed the connection
            if (!processLine(line))
               break; // 'quit'
         }
      }
      catch (IOException e) {
         if (log.isLoggable(Level.FINE)) log.fine("Telnet connection " + this.socket.getRemoteSocketAddress() + " is lost: " + e.toString());
      }
      finally {
         this.bootstrap.removeConnection(this);
         stopTimer();
         disconnect();
         closeSocket(null);
      }
   }

   /**
    * Reads one command line, the line end is '\n', a '\r' is ignored.
    * @return The line, null if the client has closed the connection
    */
   private String readLine() throws IOException {
      StringBuilder line = new StringBuilder(80);
      while (true) {
         int c = this.in.read();
         if (c == -1)
            return null;
         if (this.echo) {
            this.out.print((char)c);
            this.out.flush();
         }
         if (c == '\n')
            return line.toString();
         if (c != '\r')
            line.append((char)c);
         if (line.length() > MAX_LINE_LENGTH)
            throw new IOException("Command line is longer than " + MAX_LINE_LENGTH + " characters");
      }
   }

   /**
    * Executes one command line and sends the response to the client.
    * @return false if the connection shall be closed
    */
   private boolean processLine(String line) {
      String cmd = line.trim();

      if (cmd.equalsIgnoreCase("quit")) {
         lastCommand = "";
         stopTimer();
         disconnect();
         write("Bye" + CRLF);
         return false;
      }

      if (cmd.startsWith("echo")) {
         this.echo = !this.echo;
         write("Echo your command is now in '" + this.echo + "' mode" + CRLF);
         return true;
      }

      if (cmd.equals("help") || cmd.startsWith("help ")) {
         write(help());
         return true;
      }

      if (cmd.equals("who") || cmd.startsWith("close")) {
         if (!isLogin)
            write(getErrorText("Please login first with 'connect <loginName> <password>'"));
         else if (cmd.equals("who"))
            write(this.bootstrap.who(this));
         else
            write(closeOtherConnection(cmd.substring("close".length()).trim()));
         return true;
      }

      String result = handleCommand(line);
      if (result == null || result.length() < 1)
         result = "Command '" + cmd + "' not understood." + CRLF;
      write(result);
      return true;
   }

   /**
    * The 'close n' command.
    */
   private String closeOtherConnection(String number) {
      int index;
      try {
         index = Integer.parseInt(number);
      }
      catch (NumberFormatException e) {
         return "Bad argument to 'close' command. I need integer number here." + CRLF;
      }
      TelnetGateway other = this.bootstrap.getConnection(index);
      if (other == null)
         return "Argument out of range. Check valid ranges with 'who' command." + CRLF;
      log.info("Telnet client '" + loginName + "' closes telnet connection " + other.socket.getRemoteSocketAddress());
      other.closeSocket("Your connection is closed by another administrator, bye.");
      return "Closed " + other.socket.getRemoteSocketAddress() + CRLF;
   }

   private void write(String text) {
      this.out.print(text);
      this.out.flush();
      this.prompt = text.endsWith(CRLF);
   }

   /**
    * Closes the socket of a telnet connection, its thread then terminates and logs out.
    * @param message Is sent to the client before closing, can be null
    */
   private void closeSocket(String message) {
      if (message != null && this.out != null) {
         this.out.print(CRLF + message + CRLF);
         this.out.flush();
      }
      try {
         this.socket.close();
      }
      catch (IOException e) {
         if (log.isLoggable(Level.FINE)) log.fine("Closing telnet connection failed: " + e.toString());
      }
   }

   /** Called on the bootstrap instance */
   private void removeConnection(TelnetGateway telnetGateway) {
      synchronized (this.connections) {
         this.connections.remove(telnetGateway);
      }
   }

   /** Called on the bootstrap instance */
   private TelnetGateway getConnection(int index) {
      synchronized (this.connections) {
         if (index < 0 || index >= this.connections.size())
            return null;
         return this.connections.get(index);
      }
   }

   /** Called on the bootstrap instance, the 'who' command */
   private String who(TelnetGateway me) {
      StringBuilder sb = new StringBuilder(CRLF);
      synchronized (this.connections) {
         for (int i = 0; i < this.connections.size(); i++) {
            TelnetGateway gw = this.connections.get(i);
            sb.append((gw == me) ? "this: " : "other: ").append(i).append(". ");
            sb.append(gw.socket.getRemoteSocketAddress());
            if (gw.isLogin) sb.append(" '").append(gw.loginName).append("'");
            sb.append(CRLF);
         }
      }
      return sb.toString();
   }

   private String handleCommand(String cmd) {
      try {
         if (cmd == null || cmd.length() < 1) {
            lastCommand = "";
            return getErrorText("Ignoring your empty command.");
         }
         cmd = cmd.trim();
         if (cmd.length() < 1) {
            lastCommand = "";
            return getErrorText("Ignoring your empty command.");
         }

         // Commands without login:

         if (cmd.equalsIgnoreCase("time")) {
            lastCommand = cmd;
            return ""+new java.util.Date()+CRLF;
         }

         if (cmd.toUpperCase().startsWith("MEM")) {
            lastCommand = cmd;
            Runtime rt = Runtime.getRuntime();
            return ""+rt.totalMemory()+"/"+rt.freeMemory()+CRLF;
         }

         StringTokenizer st = new StringTokenizer(cmd, " ");
         if (!st.hasMoreTokens()) {
            lastCommand = cmd;
            return getErrorText("Ignoring your empty command.");
         }
         String cmdType = st.nextToken();
         cmdType = cmdType.trim();

         if (!st.hasMoreTokens()) {
            if (cmdType.equalsIgnoreCase("GET") ||
                cmdType.equalsIgnoreCase("SET") ||
                cmdType.equalsIgnoreCase("CONNECT")) {
               lastCommand = cmd;
               return getErrorText("Ignoring your empty command '" + cmd + "'");
            }
         }

         String query = cmd.substring(cmdType.length()).trim();

         if (cmd.equalsIgnoreCase("maxMemStr")) {
            lastCommand = cmd;
            long usedMem = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
            String freeMem = Global.byteString(Global.heapMemoryUsage-usedMem);

            String ret;
            if (Global.totalPhysicalMemorySize > 0) // JDK >= 1.5
               ret = "Physical RAM size is " + Global.byteString(Global.totalPhysicalMemorySize) + "," +
                  " this JVM has currently " + freeMem + " free available and may use max " + Global.byteString(Global.heapMemoryUsage) +
                  " and max " + Global.maxFileDescriptorCount + " file descriptors";
            else
               ret = "This JVM has currently " + freeMem + " free available and may use max " + Global.byteString(Global.heapMemoryUsage);
            return ret + "\r\n";
         }

         if (cmdType.equalsIgnoreCase("CONNECT")) {
            if (!st.hasMoreTokens()) {
               lastCommand = cmd;
               return getErrorText("Please give me a login name and password to connect: '" + cmd + " <name> <passwd>'");
            }
            String loginName = st.nextToken();
            if (!st.hasMoreTokens()) {
               lastCommand = cmd;
               return getErrorText("Please give me a password to connect: '" + cmd + " <passwd>'");
            }
            String passwd = st.nextToken();
            connect(loginName, passwd); // throws Exception or sets isLogin=true
            log.info("Successful login for telnet client '" + loginName + "', session timeout is " +
                     Timestamp.millisToNice(sessionTimeout));
            lastCommand = cmd;
            return "Successful login for user " + loginName + ", session timeout is " +
                     Timestamp.millisToNice(sessionTimeout) + CRLF;
         }

         if (!isLogin) {
            lastCommand = cmd;
            return getErrorText("Please login first with 'connect <loginName> <password>'");
         }

         // Commands with login only:

         if (cmd.equalsIgnoreCase("gc")) {
            lastCommand = cmd;
            System.gc();
            return "OK\r\n";
         }

         if (cmd.toUpperCase().startsWith("EXIT")) {
            lastCommand = cmd;
            return
              "\r\nYou are going to shutdown remote JVM!\r\n"+
              "Are you sure to do this and stop xmlBlaster? (yes/no): ";
         }

         if (cmd.equalsIgnoreCase("yes")) {
            if (lastCommand.trim().startsWith("exit")) {
               System.exit(0);
            }
         }

         if (cmd.equalsIgnoreCase("no")) {
            if (lastCommand.trim().toUpperCase().startsWith("EXIT")) {
               lastCommand = "";
               return CRLF;
            }
         }

         lastCommand = "";

         if (log.isLoggable(Level.FINE)) log.fine("Invoking cmdType=" + cmdType + " query=" + query + " from '" + cmd + "'");

         if (cmdType.equalsIgnoreCase("GET")) {
            QueryKeyData keyData = new QueryKeyData(this.glob);
            keyData.setOid("__cmd:" + query);
            MsgUnit[] msgs = commandManager.get(this.addressServer, sessionId, keyData, null);
            if (msgs.length == 0) return "NO ENTRY FOUND: " + cmd + CRLF;
            StringBuffer sb = new StringBuffer(msgs.length * 40);
            for (int ii=0; ii<msgs.length; ii++) {
               MsgUnit msg = msgs[ii];
               if ("text/plain".equalsIgnoreCase(msg.getKeyData().getContentMime()))
                  sb./*append(msg.getKey()).append("=").*/append(msg.getContentStr()).append(CRLF);
               else
                  sb.append(msg.toXml());
            }
            return sb.toString() + CRLF;
         }
         else if (cmdType.equalsIgnoreCase("SET")) {
            SetReturn ret = commandManager.set(this.addressServer, sessionId, query);
            if (ret == null) return "NO ENTRY SET: " + query + CRLF;
            return ((ret.commandWrapper==null) ? "" : ret.commandWrapper.getCommandStripAssign() + "=") + ret.returnString + CRLF;
         }
         else {
            return null;
            //return getErrorText("Ignoring unknown command '" + cmdType + "' of '" + cmd + "'" + CRLF);
         }
      }
      catch (XmlBlasterException e) {
         if (log.isLoggable(Level.FINE)) log.fine(e.toString());
         return CRLF + e.toString() + CRLF + CRLF;
      }
   }

   private final String getErrorText(String error) {
      String text = "ERROR-XmlBlaster telnet server: " + error + CRLF;
      if (isLogin) {
         text += "Try a 'get sysprop/?user.home' or 'set logging/?org.xmlBlaster=FINE' or just 'help'" + CRLF + CRLF;
      }
      else {
         text += "Try 'help'" + CRLF + CRLF;
      }
      log.info(error);
      return text;
   }

   private String help() {
      return CRLF +
             "  XmlBlaster telnet administration" + CRLF +
             "   connect [name] [passwd]  Login with your login name and password" + CRLF +
             "   get [query]              Get property or xmlBlaster state" + CRLF +
             "   set [query]              Set a property or change xmlBlaster setting" + CRLF +
             "   time                     Display current time on server" + CRLF +
             "   gc                       Run System.gc() command on remote system" + CRLF +
             "   mem [total|free]         Display amount of memory on remote system" + CRLF +
             "   maxMemStr                Display amount of memory on remote system" + CRLF +
             "   exit                     Call System.exit(0) on remote system" + CRLF +
             "   who                      List all telnet connections" + CRLF +
             "   close [n]                Close the telnet connection number n" + CRLF +
             "   echo                     Switch 'echo' mode (needed for windows telnet)" + CRLF +
             "   quit                     Logout and close this connection" + CRLF +
             "   help                     Display this help" + CRLF +
             "  For query syntax see" + CRLF +
             "  http://www.xmlblaster.org/xmlBlaster/doc/requirements/admin.telnet.html" + CRLF +
             "  http://www.xmlblaster.org/xmlBlaster/doc/requirements/admin.commands.html" + CRLF + CRLF;
   }

   public String getName() {
      return "TelnetGateway";
   }

   /**
    * Login to xmlBlaster server.
    */
   public void connect(String loginName, String passwd) throws XmlBlasterException {
      if (log.isLoggable(Level.FINER)) log.finer("Entering login(loginName=" + loginName/* + ", qos=" + qos_literal */ + ")");

      if (loginName==null || passwd==null) {
         log.severe("login failed: please use no null arguments for login()");
         throw new XmlBlasterException(this.glob, ErrorCode.USER_ILLEGALARGUMENT, ME + ".connect", "login failed: please use 'connect loginName password'");
      }

      org.xmlBlaster.client.qos.ConnectQos clientConnectQos = new org.xmlBlaster.client.qos.ConnectQos(glob, loginName, passwd);
      clientConnectQos.setSessionTimeout(sessionTimeout);
      ConnectQosServer connectQos = new ConnectQosServer(glob, clientConnectQos.getData());
      this.addressServer = new AddressServer(glob, "NATIVE", glob.getId(), (java.util.Properties)null);
      connectQos.setAddressServer(this.addressServer);
      this.connectRetQos = glob.getAuthenticate().connect(connectQos);
      this.loginName = loginName;
      this.sessionId = connectRetQos.getSecretSessionId();
      isLogin = true;

      if (connectQos.getSessionTimeout() > 0L) {
         stopTimer();
         if (log.isLoggable(Level.FINE)) log.fine("Setting expiry timer for " + loginName + " to " + connectQos.getSessionTimeout() + " msec");
         timerKey = this.glob.getTelnetSessionTimer().addTimeoutListener(this, connectQos.getSessionTimeout(), null);
      }
      else
         log.info("Session for " + loginName + " lasts forever, requested expiry timer was 0");
   }

   /**
    * Called by CommandManager on the bootstrap instance: Stops listening, logs out all telnet sessions
    * and closes their connections.
    */
   public void shutdown() {
      if (log.isLoggable(Level.FINER)) log.finer("Invoking shutdown()");
      TelnetGateway[] arr;
      synchronized (this.connections) {
         this.isShutdown = true;
         arr = this.connections.toArray(new TelnetGateway[this.connections.size()]);
         this.connections.clear();
      }
      if (this.serverSocket != null) {
         try {
            this.serverSocket.close();
         }
         catch (IOException e) {
            log.warning("Closing the telnet server socket on port " + port + " failed: " + e.toString());
         }
         this.serverSocket = null;
      }
      for (int i = 0; i < arr.length; i++) {
         arr[i].stopTimer();
         arr[i].disconnect(); // logout now, while the server is still alive
         arr[i].closeSocket("XmlBlaster server is shutting down, bye.");
      }
      stopTimer();
      disconnect();
      if (this.glob != null && this.glob.hasTelnetSessionTimer()) {
         this.glob.removeTelnetSessionTimer();
      }
      if (log.isLoggable(Level.FINE)) log.fine("Shutdown done, telnet disabled.");
   }

   /**
    * Dump state of this object into a XML ASCII string.
    */
   public final String toXml() {
      return toXml((String)null);
   }

   /**
    * Dump state of this object into a XML ASCII string.
    * @param extraOffset indenting of tags for nice output
    */
   public synchronized final String toXml(String extraOffset) {
      StringBuffer sb = new StringBuffer(1024);
      String offset = "\n ";
      if (extraOffset == null) extraOffset = "";
      offset += extraOffset;

      int numInstances;
      synchronized (this.connections) {
         numInstances = this.connections.size();
      }
      sb.append(offset).append("<telnetGateway");
      sb.append(" port='").append(this.port).append("'");
      sb.append(" loginName='").append(this.loginName).append("'");
      sb.append(" numInstances='").append(numInstances).append("'");
      sb.append(">");
      if (this.glob.hasTelnetSessionTimer()) {
         sb.append(offset).append(" <hasTimer/>");
      }
      sb.append(offset).append("</telnetGateway>");

      return sb.toString();
   }
}

