
public class ServiceException extends RuntimeException {

    private final int statusCode;

    public ServiceException(String message)
    {
        super(message);
        statusCode = -1;
    }

    public ServiceException(String message, Throwable cause)
    {
        super(message, cause);
        statusCode = -1;
    }

    public ServiceException(String message, int statusCode)
    {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode()
    {
        return statusCode;
    }
}
